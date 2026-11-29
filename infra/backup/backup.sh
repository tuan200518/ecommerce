#!/bin/sh
# Sao lưu mọi database của hệ thống (mỗi service một file .dump), kiểm tra khôi phục được, xoay vòng.
#
#   backup.sh loop                      chạy định kỳ (mặc định của container)
#   backup.sh once                      sao lưu ngay một lần
#   backup.sh list                      liệt kê các bản sao lưu
#   backup.sh verify <bản>              khôi phục thử từng file vào database tạm rồi xóa
#   backup.sh restore <bản> <db>        khôi phục vào database MỚI <db>_restored (không đụng dữ liệu đang chạy)
#   backup.sh restore <bản> <db> --overwrite   GHI ĐÈ database đang chạy (dừng service tương ứng trước)
#
# Không sao lưu: Kafka, Redis (dựng lại được) và file .env – hãy cất .env riêng, mất MFA_KEY là mất mọi thiết lập MFA.
set -eu
umask 077

DIR=/backups
STATUS=/tmp/status
# Biến trong sh là toàn cục (không có "local" chuẩn) → mỗi hàm dùng tên biến riêng
export PGOPTIONS="-c client_min_messages=warning"
INTERVAL=$(( ${BACKUP_INTERVAL_HOURS:-24} * 3600 ))
KEEP=${BACKUP_KEEP:-7}

log() { echo "$(date -u +%Y-%m-%dT%H:%M:%SZ) $*"; }
sql() { psql -X -q -v ON_ERROR_STOP=1 -tA -d postgres "$@"; }
databases() { sql -c "SELECT datname FROM pg_database WHERE datname LIKE '%\_db' AND datname NOT LIKE 'zz\_%' ORDER BY 1"; }
# Chỉ các bản hoàn chỉnh: thư mục tên theo thời gian (bản đang ghi dở có đuôi .tmp)
finished() { find "$DIR" -mindepth 1 -maxdepth 1 -type d -name '20??????T??????Z' | sort; }

check_set() {
    [ -f "$1/SHA256SUMS" ] || { log "LỖI: không có bản sao lưu hoàn chỉnh tại $1"; return 1; }
    (cd "$1" && sha256sum -c -s SHA256SUMS) || { log "LỖI: file sao lưu bị hỏng (sai checksum) tại $1"; return 1; }
}

verify() {
    check_set "$1" || return 1
    for f in "$1"/*.dump; do
        db=$(basename "$f" .dump)
        check_db="zz_verify_$db"
        sql -c "DROP DATABASE IF EXISTS \"$check_db\"" -c "CREATE DATABASE \"$check_db\"" || return 1
        if ! pg_restore --exit-on-error --no-owner -d "$check_db" "$f"; then
            sql -c "DROP DATABASE IF EXISTS \"$check_db\""
            log "LỖI: không khôi phục được $db"
            return 1
        fi
        tables=$(psql -X -tA -d "$check_db" -c "SELECT count(*) FROM information_schema.tables WHERE table_schema='public'")
        sql -c "DROP DATABASE \"$check_db\""
        [ "$tables" -gt 0 ] || [ "$(wc -c < "$f")" -lt 2000 ] || { log "LỖI: $db khôi phục ra rỗng"; return 1; }
        log "  $db: khôi phục thử OK ($tables bảng)"
    done
}

once() {
    name=$(date -u +%Y%m%dT%H%M%SZ)
    tmp="$DIR/$name.tmp"
    list=$(databases) || { log "LỖI: không kết nối được PostgreSQL"; return 1; }
    [ -n "$list" ] || { log "LỖI: không thấy database nào"; return 1; }
    mkdir -p "$tmp" || return 1
    for db in $list; do
        pg_dump -Fc -d "$db" -f "$tmp/$db.dump" || { log "LỖI: pg_dump $db thất bại"; rm -rf "$tmp"; return 1; }
    done
    (cd "$tmp" && sha256sum ./*.dump > SHA256SUMS) || return 1
    if [ "${BACKUP_VERIFY:-true}" = true ]; then
        verify "$tmp" || { mv "$tmp" "$DIR/$name.failed"; return 1; }
    fi
    mv "$tmp" "$DIR/$name" || return 1
    log "Đã sao lưu $(echo "$list" | wc -l) database vào backups/$name ($(du -sh "$DIR/$name" | cut -f1))"
    # Chỉ xoay vòng SAU khi có bản mới thành công → không bao giờ xóa bản tốt cuối cùng
    finished | head -n "-$KEEP" | while read -r old; do rm -rf "$old"; log "Đã xóa bản cũ $(basename "$old")"; done
}

last_success() {
    last=$(finished | tail -1)
    if [ -n "$last" ]; then stat -c %Y "$last/SHA256SUMS"; else echo 0; fi
}

metrics() {
    body="# TYPE shop_backup_last_success_timestamp_seconds gauge
shop_backup_last_success_timestamp_seconds $(last_success)
# TYPE shop_backup_last_run_ok gauge
shop_backup_last_run_ok $(cat "$STATUS" 2>/dev/null || echo 1)
"
    printf 'HTTP/1.0 200 OK\r\nContent-Type: text/plain; version=0.0.4\r\nContent-Length: %s\r\nConnection: close\r\n\r\n%s' "${#body}" "$body"
}

loop() {
    nc -lk -p 9109 -e sh /backup.sh metrics &
    nc_pid=$!
    trap 'kill "$nc_pid" 2>/dev/null; exit 0' TERM INT
    find "$DIR" -mindepth 1 -maxdepth 1 -name '*.tmp' -exec rm -rf {} + # bản dở dang của lần chạy bị ngắt
    while true; do
        # Khởi động lại container không tạo thêm bản sao lưu nếu bản gần nhất còn mới
        wait_s=$(( $(last_success) + INTERVAL - $(date +%s) ))
        if [ "$wait_s" -gt 0 ]; then sleep "$wait_s" & wait $!; fi
        if ( once ); then echo 1 > "$STATUS"; else
            echo 0 > "$STATUS"
            log "Sao lưu THẤT BẠI – thử lại sau 10 phút"
            sleep 600 & wait $!
        fi
    done
}

restore() {
    set_dir="$DIR/${1:?thiếu tên bản sao lưu}"
    db="${2:?thiếu tên database}"
    check_set "$set_dir"
    [ -f "$set_dir/$db.dump" ] || { log "LỖI: bản này không có $db"; exit 1; }
    if [ "${3:-}" = --overwrite ]; then target="$db"; else target="${db}_restored"; fi
    if [ "$target" = "$db" ]; then
        log "GHI ĐÈ database $db"
        # Từ chối khi service còn kết nối: khôi phục giữa chừng sẽ để lại dữ liệu lẫn lộn
        n=$(sql -c "SELECT count(*) FROM pg_stat_activity WHERE datname = '$db'")
        [ "$n" = 0 ] || { log "LỖI: còn $n kết nối tới $db – dừng service tương ứng trước (docker compose stop ...)"; exit 1; }
        # Khôi phục xong vào database tạm rồi mới đổi tên → lỗi giữa chừng không làm mất dữ liệu hiện tại
        sql -c "DROP DATABASE IF EXISTS \"zz_new_$db\"" -c "CREATE DATABASE \"zz_new_$db\""
        pg_restore --exit-on-error -d "zz_new_$db" "$set_dir/$db.dump"
        old="zz_before_restore_${db}_$(date -u +%Y%m%d%H%M%S)"
        sql -c "ALTER DATABASE \"$db\" RENAME TO \"$old\"" -c "ALTER DATABASE \"zz_new_$db\" RENAME TO \"$db\""
        log "Xong. Dữ liệu trước khi khôi phục được giữ ở database $old"
    else
        sql -c "CREATE DATABASE \"$target\""
        pg_restore --exit-on-error -d "$target" "$set_dir/$db.dump"
        log "Đã khôi phục vào database $target (dữ liệu đang chạy không bị đụng tới)"
    fi
}

case "${1:-loop}" in
    loop) loop ;;
    once) once ;;
    metrics) metrics ;;
    list) finished | while read -r d; do echo "$(basename "$d")  $(du -sh "$d" | cut -f1)  $(find "$d" -name '*.dump' | wc -l) database"; done ;;
    verify) verify "$DIR/${2:?thiếu tên bản sao lưu}" ;;
    restore) shift; restore "$@" ;;
    *) echo "Lệnh không hợp lệ: $1" >&2; exit 2 ;;
esac
