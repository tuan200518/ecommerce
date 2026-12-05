# Build toàn bộ ảnh của hệ thống trong MỘT lệnh (docker buildx bake): 19 service + frontend.
# BuildKit dùng chung stage Maven cho cả 19 ảnh service → reactor chỉ build một lần.
#
#   Máy cá nhân (nạp vào Docker, tên giống "docker compose build"):  docker buildx bake -f docker-bake.hcl --load
#   CI (.github/workflows/images.yml) đẩy lên GHCR:
#     REGISTRY=ghcr.io/<chủ-repo>/ecommerce/ TAGS=sha-abc1234,main PLATFORMS=linux/amd64,linux/arm64 \
#       docker buildx bake -f docker-bake.hcl --push
# Luôn ghi "-f docker-bake.hcl": không có -f, bake tự đọc thêm docker-compose.yml và gộp target trùng tên.
#
# Danh sách service phải khớp "services:" trong deploy/helm/shop/values.yaml (CI kiểm tra).

variable "REGISTRY" {
  # Tiền tố tên ảnh; mặc định trùng tên ảnh của docker compose (project shop-platform)
  default = "shop-platform-"
}

variable "TAGS" {
  # Danh sách tag cách nhau bằng dấu phẩy
  default = "latest"
}

variable "PLATFORMS" {
  default = ""
}

variable "SOURCE_URL" {
  # Nhãn org.opencontainers.image.source: GHCR dựa vào đây để gắn package với repo
  default = ""
}

variable "REVISION" {
  default = ""
}

variable "SERVICES" {
  default = [
    "api-gateway", "auth-service", "user-service", "product-service", "cart-service", "order-service",
    "inventory-service", "payment-service", "notification-service", "analytics-service", "simulator-service",
    "fraud-service", "loyalty-service", "shipping-service", "review-service", "promotion-service",
    "audit-service", "support-service", "recommendation-service",
  ]
}

function "image_tags" {
  params = [name]
  result = [for t in split(",", TAGS) : "${REGISTRY}${name}:${t}"]
}

group "default" {
  targets = ["services", "frontend"]
}

target "_common" {
  platforms = PLATFORMS == "" ? [] : split(",", PLATFORMS)
  labels = {
    "org.opencontainers.image.source"   = SOURCE_URL
    "org.opencontainers.image.revision" = REVISION
  }
}

target "services" {
  name       = svc
  matrix     = { svc = SERVICES }
  inherits   = ["_common"]
  context    = "."
  dockerfile = "docker/service.Dockerfile"
  args       = { SERVICE = svc }
  tags       = image_tags(svc)
  labels     = { "org.opencontainers.image.title" = svc }
}

target "frontend" {
  inherits = ["_common"]
  context  = "frontend"
  tags     = image_tags("frontend")
  labels   = { "org.opencontainers.image.title" = "frontend" }
}
