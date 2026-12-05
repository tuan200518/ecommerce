# GitOps: GitHub Actions → GHCR → Argo CD

Cụm Kubernetes không nhận lệnh `helm upgrade` hay `kubectl apply` từ người. **Git là nguồn sự thật duy nhất**:
Argo CD chạy trong cụm, liên tục so cụm với nhánh `main` và tự đưa cụm về đúng như git.

```
git push main
  └─ CI (.github/workflows/ci.yml)
       backend / frontend / helm / config   test, kiểm tra chart và cấu hình
       images   docker buildx bake → 20 ảnh amd64+arm64 → ghcr.io/<chủ>/<repo>/<service>:sha-<commit>
                (kèm SBOM + provenance)
       scan     Trivy: CRITICAL có bản vá → dừng, không deploy (ngoại lệ có hạn trong .trivyignore.yaml)
       deploy   chỉ khi MỌI job trên qua: commit "deploy(k3d): sha-…" sửa image.tag trong envs/k3d/values.yaml
  └─ Argo CD (trong cụm, hỏi git mỗi ~60 giây)
       thấy commit mới → render chart deploy/helm/shop + envs/k3d/values.yaml → cuộn từng Deployment
```

| Thư mục / file | Vai trò |
|---|---|
| `apps/shop.yaml` | Application của Argo CD: chart + file values nào, nhánh nào, tự đồng bộ / tự sửa / tự xóa |
| `envs/k3d/values.yaml` | Giá trị riêng của môi trường k3d; `image.tag` do CI ghi |
| `argocd/values.yaml` | Cấu hình cài Argo CD tối giản (không Dex, không notifications) |
| `argocd-up.sh` | Cài Argo CD vào cụm k3d và tạo Application |

## Cài đặt

Điều kiện: CI đã chạy xong trên `main` ít nhất một lần, tức là đã có ảnh trên GHCR và commit `deploy(k3d): …`.

```bash
bash deploy/gitops/argocd-up.sh
```

- Website: http://localhost:8000
- Argo CD: http://argocd.localhost:8000, tài khoản `admin`. Lấy mật khẩu bằng lệnh:
  `kubectl -n argocd get secret argocd-initial-admin-secret -o jsonpath='{.data.password}' | base64 -d`

**Package GHCR**: repo này public, nên package do workflow đẩy lên cũng public. Đã kiểm tra: kéo manifest không cần đăng nhập trả 200, cụm kéo ảnh không cần Secret. Với repo private (hoặc khi package bị đặt private), cần tạo Personal Access Token quyền `read:packages` rồi chạy `GHCR_TOKEN=<token> bash deploy/gitops/argocd-up.sh`. Script sẽ tạo Secret `ghcr-pull`, mà chart đã khai báo sẵn trong `imagePullSecrets`.

Nếu cụm đang chạy bằng `deploy/local/k3d-up.sh`, script sẽ gỡ hồ sơ release Helm nhưng **giữ nguyên tài nguyên**. Argo CD nhận quản lý và cuộn dần sang ảnh GHCR, website không bị gián đoạn. Sau đó `k3d-up.sh` sẽ từ chối chạy trên cụm này để helm và Argo CD không ghi đè lẫn nhau.

## Thao tác hằng ngày (đều qua git)

| Muốn | Làm |
|---|---|
| Triển khai code mới | Push lên `main`. CI tự build, quét, rồi commit tag. Khoảng 1 phút sau commit đó, Argo CD bắt đầu cuộn bản mới. Commit chỉ đổi tài liệu, chart hay cấu hình hạ tầng thì CI không build lại ảnh (job `changes`); thay đổi chart vẫn được Argo CD áp vì nó đọc chart thẳng từ git. |
| Rollback | `git revert <commit deploy(k3d): …>` rồi push. Argo CD đưa về tag cũ; ảnh cũ vẫn còn trên GHCR. |
| Đổi cấu hình hoặc số bản sao | Sửa `envs/k3d/values.yaml` hoặc chart, rồi commit và push |
| Ai đó sửa tay trên cụm (`kubectl scale`, `kubectl edit`) | `selfHeal` tự đưa về đúng như git (chưa đo riêng thời gian) |
| Cứu cụm khi đang quá tải | Tạm tắt auto-sync: `kubectl -n argocd patch application shop --type json -p '[{"op":"remove","path":"/spec/syncPolicy/automated"}]'`, xử lý xong thì chạy lại `argocd-up.sh` để bật lại |
| Xem đang chạy bản nào | `kubectl -n argocd get application shop`, hoặc giao diện Argo CD (cột revision = commit git) |

## Chi tiết đáng chú ý

- **Cuộn theo đợt.** `rolloutBatchSize` (k3d: 3) chia 19 service thành các đợt; đợt trước Healthy thì Argo CD mới làm đợt sau, và bản lỗi dừng ngay ở đợt đầu. Trên laptop (một node 10 GB), cuộn cả 19 JVM vẫn làm nhiều request bị timeout: xem kết quả đo ở mục 15 ARCHITECTURE.

- **Thứ tự đồng bộ.** Postgres có `argocd.argoproj.io/sync-wave: "-1"`. Job `db-init` (tạo database còn thiếu) là hook `Sync` ở cùng sóng và tự chờ `pg_isready`. Argo CD chờ sóng -1 khỏe rồi mới tạo các service. Nếu để Argo tự đổi `helm.sh/hook: pre-upgrade` thành PreSync, thì ở lần đồng bộ đầu tiên job sẽ chạy khi chưa có Postgres.
- **Bí mật không nằm trong git.** `shop-secrets` (và `ghcr-pull`) được tạo bởi script từ `.env`, nên Argo CD không theo dõi chúng và cũng không xóa chúng. Trên môi trường thật thì dùng Sealed Secrets hoặc External Secrets Operator.
- **Không về bản cũ.** Nếu một lượt CI cũ xong muộn hơn lượt mới, job deploy sẽ bỏ qua vì commit của nó là tổ tiên của commit đang chạy.
- **Commit của bot không kích hoạt CI.** Commit đẩy bằng `GITHUB_TOKEN` không tạo lượt chạy workflow mới, nên không có vòng lặp. Hệ quả là nhánh `main` trên máy bạn sẽ đi sau GitHub vài commit `deploy(k3d)`, cần `git pull` trước khi làm tiếp.
- **Webhook.** Cụm nằm trên máy cá nhân nên GitHub không gọi vào được; Argo CD tự hỏi git mỗi khoảng 60 giây (`timeout.reconciliation`). Trên cloud thì cấu hình webhook để triển khai gần như tức thì.
