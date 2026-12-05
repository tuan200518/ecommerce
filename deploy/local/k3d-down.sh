#!/usr/bin/env bash
# Xóa cụm k3d (cả dữ liệu PostgreSQL / Kafka trong cụm). Stack docker compose không bị ảnh hưởng.
set -euo pipefail
CLUSTER=${CLUSTER:-shop}
k3d cluster delete "$CLUSTER"
