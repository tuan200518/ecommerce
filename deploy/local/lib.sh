# shellcheck shell=bash
# Hàm dùng chung cho deploy/local/k3d-up.sh và deploy/gitops/argocd-up.sh (được "source", không chạy trực tiếp).
# Yêu cầu thư mục hiện tại là gốc repo.

env_get() { grep -E "^$1=" .env | head -1 | cut -d= -f2- | tr -d '\r"'; }

# Tạo cụm k3d nếu chưa có, khởi động lại nếu đã dừng (k3d cluster stop), rồi chuyển kubectl sang cụm đó.
# Cổng HTTP của máy → Traefik (ingress controller có sẵn của k3s) → các Ingress (website, Argo CD)
ensure_cluster() {
  local cluster=$1 http_port=$2
  if ! k3d cluster get "$cluster" >/dev/null 2>&1; then
    k3d cluster create "$cluster" --servers 1 --agents 0 -p "${http_port}:80@loadbalancer" --wait
  else
    k3d cluster start "$cluster" --wait >/dev/null
  fi
  kubectl config use-context "k3d-$cluster" >/dev/null
}

# Namespace + Secret "shop-secrets" đọc từ .env – mật khẩu không đi qua Helm hay git
apply_secrets() {
  local ns=$1
  [ -f .env ] || { echo "Thiếu .env – chạy scripts/init-env trước" >&2; return 1; }
  kubectl create namespace "$ns" --dry-run=client -o yaml | kubectl apply -f - >/dev/null
  # Biến toàn cục + trap EXIT: script dừng giữa chừng (set -e) thì file tạm chứa mật khẩu vẫn bị xóa
  SHOP_SECRET_FILE=$(mktemp)
  trap 'rm -f "$SHOP_SECRET_FILE"' EXIT
  chmod 600 "$SHOP_SECRET_FILE"
  {
    echo "postgres-password=$(env_get POSTGRES_PASSWORD)"
    echo "redis-password=$(env_get REDIS_PASSWORD)"
    echo "jwt-secret=$(env_get JWT_SECRET)"
    echo "mfa-key=$(env_get MFA_KEY)"
    echo "alert-webhook-token=$(env_get ALERT_WEBHOOK_TOKEN)"
  } > "$SHOP_SECRET_FILE"
  # Chỉ xét phần sau dấu "=" ĐẦU TIÊN (MFA_KEY là base64, có thể kết thúc bằng "=")
  if grep -qE '^[a-z-]+=$' "$SHOP_SECRET_FILE"; then
    echo "Thiếu biến bí mật trong .env – chạy lại scripts/init-env" >&2
    return 1
  fi
  kubectl -n "$ns" create secret generic shop-secrets --from-env-file="$SHOP_SECRET_FILE" \
    --dry-run=client -o yaml | kubectl apply -f - >/dev/null
  rm -f "$SHOP_SECRET_FILE"
}
