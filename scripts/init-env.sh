#!/usr/bin/env bash
# Tạo .env với bí mật ngẫu nhiên và đồng bộ mật khẩu vào dữ liệu đã có (PostgreSQL, Grafana). Chạy lại bao nhiêu lần
# cũng được: giá trị đã có trong .env không bao giờ bị ghi đè.
set -euo pipefail
cd "$(dirname "$0")/.."

command -v openssl >/dev/null || { echo "Cần openssl để sinh bí mật ngẫu nhiên" >&2; exit 1; }
umask 077
if [ ! -f .env ]; then
    cp .env.example .env
    echo "Đã tạo .env từ .env.example"
fi
# Biến có ở .env.example nhưng chưa có trong .env (nâng cấp từ phiên bản cũ)
while IFS= read -r line; do
    name=${line%%=*}
    grep -q "^$name=" .env || { printf '\n%s' "$line" >> .env; echo "Đã thêm $name vào .env"; }
done < <(grep -E '^[A-Z_]+=' .env.example)

value() { sed -n "s/^$1=//p" .env | tail -1 | tr -d '\r'; }
ensure() { # tên, lệnh sinh giá trị
    local current new
    current=$(value "$1")
    case "$current" in
        ''|change-me*) ;;
        shop|admin) ;; # mật khẩu mặc định của các phiên bản trước 2.4
        *) return 0 ;;
    esac
    new=$($2)
    awk -v n="$1" -v v="$new" 'index($0, n "=") == 1 { print n "=" v; next } { print }' .env > .env.new
    mv .env.new .env
    echo "Đã sinh $1"
}
# Giá trị mặc định cũ của JAVA_OPTS (trước đợt tối ưu) → thay bằng mặc định mới; tự đặt khác thì giữ nguyên
if [ "$(value JAVA_OPTS)" = "-Xms64m -Xmx320m -XX:+UseSerialGC" ]; then
    new_opts=$(sed -n 's/^JAVA_OPTS=//p' .env.example | tr -d '')
    awk -v v="$new_opts" 'index($0, "JAVA_OPTS=") == 1 { print "JAVA_OPTS=" v; next } { print }' .env > .env.new
    mv .env.new .env
    echo "Đã cập nhật JAVA_OPTS lên cấu hình tiết kiệm RAM"
fi
hex() { openssl rand -hex 24; }
long() { openssl rand -hex 48; }
key() { openssl rand -base64 32; }
ensure POSTGRES_PASSWORD hex
ensure REDIS_PASSWORD hex
ensure JWT_SECRET long
ensure MFA_KEY key
ensure ALERT_WEBHOOK_TOKEN hex
ensure GRAFANA_PASSWORD hex
mkdir -p backups

# ---- Dữ liệu đã có từ trước: mật khẩu nằm trong volume, đổi .env thôi thì service không đăng nhập được
if ! docker info >/dev/null 2>&1; then
    echo "Docker chưa chạy – bỏ qua bước đồng bộ mật khẩu. Nếu đã có dữ liệu cũ, hãy bật Docker rồi chạy lại script này."
    exit 0
fi
project=${COMPOSE_PROJECT_NAME:-shop-platform} # "name:" trong docker-compose.yml
if docker volume inspect "${project}_postgres-data" >/dev/null 2>&1; then
    user=$(value POSTGRES_USER); user=${user:-shop}
    password=$(value POSTGRES_PASSWORD)
    case "$user$password" in *[!A-Za-z0-9_-]*) echo "POSTGRES_USER/POSTGRES_PASSWORD chỉ dùng chữ, số, _ và -" >&2; exit 1 ;; esac
    docker compose up -d --no-deps postgres || { sleep 4; docker compose up -d --no-deps postgres; }
    for _ in $(seq 1 60); do docker compose exec -T postgres pg_isready -q -U "$user" && break; sleep 1; done
    printf "ALTER ROLE \"%s\" PASSWORD '%s';\n" "$user" "$password" \
        | docker compose exec -T postgres psql -q -v ON_ERROR_STOP=1 -U "$user" -d postgres
    echo "Đã đồng bộ mật khẩu PostgreSQL"
fi
if docker volume inspect "${project}_grafana-data" >/dev/null 2>&1; then
    value GRAFANA_PASSWORD | docker compose run --rm -T --no-deps --entrypoint grafana grafana \
        cli --homepath /usr/share/grafana admin reset-admin-password --password-from-stdin >/dev/null 2>&1 \
        && echo "Đã đồng bộ mật khẩu Grafana" || echo "CẢNH BÁO: chưa đổi được mật khẩu Grafana" >&2
fi
echo "Xong. Khởi động: docker compose up -d --build"
