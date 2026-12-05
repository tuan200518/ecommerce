#!/usr/bin/env bash
# Dựng cụm Kubernetes cục bộ bằng k3d (k3s chạy trong Docker) rồi cài chart deploy/helm/shop bằng helm,
# với ảnh build ngay trên máy (không cần registry). Muốn triển khai kiểu GitOps (ảnh GHCR + Argo CD):
# deploy/gitops/argocd-up.sh.
# Chạy từ bất kỳ đâu (Git Bash trên Windows, Linux, macOS):   bash deploy/local/k3d-up.sh [tham số thêm cho helm]
#   ví dụ: bash deploy/local/k3d-up.sh --set replicas.order-service=2
# Cần: docker, k3d, kubectl, helm, và file .env (scripts/init-env). Website: http://localhost:${HTTP_PORT:-8000}
# RAM: ~6,5 GB cho cả hệ thống – dừng stack compose trước (docker compose stop).
set -euo pipefail

CLUSTER=${CLUSTER:-shop}
NS=${NS:-shop}
HTTP_PORT=${HTTP_PORT:-8000}
cd "$(dirname "$0")/../.."
# shellcheck source=deploy/local/lib.sh
. deploy/local/lib.sh

[ -f .env ] || { echo "Thiếu .env – chạy scripts/init-env trước" >&2; exit 1; }

echo "==> 1/4 Cụm k3d '$CLUSTER'"
ensure_cluster "$CLUSTER" "$HTTP_PORT"
if kubectl -n argocd get application shop >/dev/null 2>&1; then
  echo "Cụm đang do Argo CD quản lý (deploy/gitops) – helm và Argo CD sẽ ghi đè lẫn nhau." >&2
  echo "Thay đổi qua git, hoặc xóa Application trước: kubectl -n argocd delete application shop" >&2
  exit 1
fi

echo "==> 2/4 Build ảnh và nạp vào cụm (không cần registry)"
docker compose build
mapfile -t APP_IMAGES < <(docker compose config --images | grep '^shop-platform-' | sort -u)
INFRA_IMAGES=(postgres:16-alpine apache/kafka:3.9.0 redis:7.4-alpine axllent/mailpit:v1.21.8 busybox:1.37)
for img in "${INFRA_IMAGES[@]}"; do docker image inspect "$img" >/dev/null 2>&1 || docker pull -q "$img"; done
# Chỉ lưu nền tảng của máy: với containerd image store của Docker Desktop, "docker save" ảnh nhiều kiến trúc
# tham chiếu lớp của nền tảng khác không có trên máy → ctr import báo "content digest ... not found".
ARCH=$(docker version --format '{{.Server.Arch}}')
TAR_DIR=$(mktemp -d)
docker save --platform "linux/$ARCH" -o "$TAR_DIR/images.tar" "${APP_IMAGES[@]}" "${INFRA_IMAGES[@]}"
k3d image import -c "$CLUSTER" "$TAR_DIR/images.tar"
rm -rf "$TAR_DIR"
# k3d vẫn in "Successfully imported" khi ctr import lỗi → tự kiểm tra từng ảnh trong node
NODE_IMAGES=$(docker exec "k3d-$CLUSTER-server-0" ctr -n k8s.io images ls -q)
missing=0
for img in "${APP_IMAGES[@]}" "${INFRA_IMAGES[@]}"; do
  ref=$img; [[ $ref == *:* ]] || ref="$ref:latest"
  grep -qF "/$ref" <<<"$NODE_IMAGES" || { echo "Ảnh chưa vào được cụm: $ref" >&2; missing=1; }
done
[ "$missing" = 0 ] || exit 1

echo "==> 3/4 Namespace '$NS' và Secret (đọc từ .env, không qua Helm)"
apply_secrets "$NS"

echo "==> 4/4 helm upgrade --install"
helm upgrade --install shop deploy/helm/shop -n "$NS" --set "publicUrl=http://localhost:${HTTP_PORT}" "$@"

cat <<EOF

Đã cài. JVM cần 1–3 phút để sẵn sàng:
  kubectl -n $NS get pods -w
  Website: http://localhost:${HTTP_PORT}   (admin@shop.local / Admin@123)
Gỡ: bash deploy/local/k3d-down.sh
EOF
