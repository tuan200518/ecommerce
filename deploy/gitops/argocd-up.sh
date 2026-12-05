#!/usr/bin/env bash
# Chuyển cụm k3d sang GitOps: cài Argo CD rồi giao cho nó triển khai chart deploy/helm/shop từ GitHub (nhánh main)
# với ảnh do CI build sẵn trên GHCR. Từ đó mọi thay đổi đi qua git:
#   git push → CI (test, build, quét) → commit tag mới vào deploy/gitops/envs/k3d → Argo CD cuộn bản mới.
#
#   bash deploy/gitops/argocd-up.sh
#
# Cần: docker, k3d, kubectl, helm, file .env; CI đã chạy xong ít nhất một lần trên main (có ảnh trên GHCR).
# Biến tùy chọn:
#   GHCR_TOKEN=<PAT quyền read:packages>  khi package GHCR để private (GHCR_USER mặc định = chủ repo origin)
#   REVISION=<nhánh>                      theo dõi nhánh khác main (thử nghiệm)
#   REPO_URL=<url git>                    repo khác repo trong apps/shop.yaml (bản fork, git server thử nghiệm)
# Cụm đang chạy bằng deploy/local/k3d-up.sh vẫn dùng được: Argo CD nhận quản lý tài nguyên có sẵn, không dựng lại.
set -euo pipefail

CLUSTER=${CLUSTER:-shop}
NS=${NS:-shop}
HTTP_PORT=${HTTP_PORT:-8000}
REVISION=${REVISION:-main}
REPO_URL=${REPO_URL:-}
ARGOCD_CHART_VERSION=10.20.4   # Argo CD v3.6.4
cd "$(dirname "$0")/../.."
# shellcheck source=deploy/local/lib.sh
. deploy/local/lib.sh

[ -f .env ] || { echo "Thiếu .env – chạy scripts/init-env trước" >&2; exit 1; }

echo "==> 1/5 Cụm k3d '$CLUSTER'"
ensure_cluster "$CLUSTER" "$HTTP_PORT"

echo "==> 2/5 Secret (đọc từ .env – bí mật không nằm trong git nên Argo CD không quản lý)"
apply_secrets "$NS"
if [ -n "${GHCR_TOKEN:-}" ]; then
  owner=$(git remote get-url origin | sed -E 's#.*github.com[:/]([^/]+)/.*#\1#')
  kubectl -n "$NS" create secret docker-registry ghcr-pull --docker-server=ghcr.io \
    --docker-username="${GHCR_USER:-$owner}" --docker-password="$GHCR_TOKEN" \
    --dry-run=client -o yaml | kubectl apply -f - >/dev/null
  echo "    đã tạo Secret ghcr-pull"
fi

echo "==> 3/5 Argo CD (chart $ARGOCD_CHART_VERSION)"
# Chart OCI: không phụ thuộc "helm repo add/update" trên từng máy (--repo vẫn dò cache của repo trùng URL đã thêm).
# Thử lại: ngay sau "k3d cluster start", ~20 JVM khởi động cùng lúc làm API server trả timeout (đo được 05/12).
for attempt in 1 2 3 4 5; do
  if helm upgrade --install argocd oci://ghcr.io/argoproj/argo-helm/argo-cd --version "$ARGOCD_CHART_VERSION" \
       -n argocd --create-namespace -f deploy/gitops/argocd/values.yaml --wait --timeout 10m; then
    break
  fi
  [ "$attempt" -lt 5 ] || { echo "Cài Argo CD thất bại 5 lần" >&2; exit 1; }
  echo "    lần $attempt lỗi (API server bận?) – thử lại sau 30 giây"
  sleep 30
done

echo "==> 4/5 Giao namespace '$NS' cho Argo CD"
if helm status shop -n "$NS" >/dev/null 2>&1; then
  # Cụm cài bằng helm (deploy/local/k3d-up.sh): xóa hồ sơ release của Helm nhưng GIỮ tài nguyên – Argo CD nhận quản lý
  # và cuộn dần sang ảnh GHCR, website không gián đoạn. Không xóa thì helm và Argo CD cùng ghi một thứ.
  kubectl -n "$NS" delete secret -l owner=helm,name=shop >/dev/null
  # PDB chỉ có khi một service chạy ≥ 2 bản sao; Argo CD không xóa thứ nó không tạo → dọn trước, cần thì nó tạo lại
  kubectl -n "$NS" delete pdb -l app.kubernetes.io/part-of=shop --ignore-not-found >/dev/null
  echo "    đã gỡ release Helm 'shop' (tài nguyên giữ nguyên)"
fi

echo "==> 5/5 Application 'shop' (theo dõi nhánh $REVISION)"
# Sửa nhánh/repo trên bản sao cục bộ rồi mới apply một lần: apply xong mới patch thì Argo CD có thể kịp
# đồng bộ theo nguồn cũ trong khoảnh khắc ở giữa.
ops=()
for i in 0 1; do
  ops+=("{\"op\": \"replace\", \"path\": \"/spec/sources/$i/targetRevision\", \"value\": \"$REVISION\"}")
  [ -z "$REPO_URL" ] || ops+=("{\"op\": \"replace\", \"path\": \"/spec/sources/$i/repoURL\", \"value\": \"$REPO_URL\"}")
done
kubectl patch --local -f deploy/gitops/apps/shop.yaml --type json -p "[$(IFS=,; echo "${ops[*]}")]" -o yaml \
  | kubectl apply -f - >/dev/null

echo "    chờ Argo CD đồng bộ (lần đầu kéo ~20 ảnh từ GHCR, JVM khởi động 1–3 phút)..."
# Chờ Synced TRƯỚC: lúc chưa đồng bộ, tài nguyên cũ (vd Deployment 0 bản sao) vẫn có thể được tính là Healthy.
# Đồng bộ chỉ xong khi đợt cuối được áp: 7 đợt × 1–2 phút trên laptop (đo ngày 05/12) → chờ tới WAIT_MINUTES.
WAIT_MINUTES=${WAIT_MINUTES:-30}
if kubectl -n argocd wait application/shop --for=jsonpath='{.status.sync.status}'=Synced --timeout="${WAIT_MINUTES}m" >/dev/null \
   && kubectl -n argocd wait application/shop --for=jsonpath='{.status.health.status}'=Healthy --timeout=10m >/dev/null; then
  echo "    shop: $(kubectl -n argocd get application shop -o jsonpath='{.status.sync.status} / {.status.health.status} @ {.status.sync.revisions[0]}')"
else
  echo "Chưa Synced/Healthy sau thời gian chờ (Argo CD vẫn tiếp tục) – xem: kubectl -n argocd get application shop; kubectl -n $NS get pods" >&2
fi

cat <<EOF

Website : http://localhost:${HTTP_PORT}            (admin@shop.local / Admin@123)
Argo CD : http://argocd.localhost:${HTTP_PORT}     (tài khoản admin, mật khẩu lấy bằng lệnh dưới)
  kubectl -n argocd get secret argocd-initial-admin-secret -o jsonpath='{.data.password}' | base64 -d; echo
Theo dõi: kubectl -n argocd get application shop -w
Cách dùng (deploy, rollback, self-heal): deploy/gitops/README.md
EOF
