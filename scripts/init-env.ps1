# Tạo .env với bí mật ngẫu nhiên và đồng bộ mật khẩu vào dữ liệu đã có (PostgreSQL, Grafana). Chạy lại bao nhiêu lần
# cũng được: giá trị đã có trong .env không bao giờ bị ghi đè. Chạy:
#   powershell -ExecutionPolicy Bypass -File scripts\init-env.ps1
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false) } catch { }
$root = Split-Path -Parent $PSScriptRoot
Set-Location -LiteralPath $root
$utf8 = New-Object System.Text.UTF8Encoding($false)
$envFile = Join-Path $root '.env'
$example = Join-Path $root '.env.example'

function Get-RandomBytes([int]$n) {
    $b = New-Object byte[] $n
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    $rng.GetBytes($b)
    $rng.Dispose()
    return , $b
}
function New-Hex([int]$n) { return -join ((Get-RandomBytes $n) | ForEach-Object { $_.ToString('x2') }) }

if (-not (Test-Path -LiteralPath $envFile)) {
    [IO.File]::WriteAllText($envFile, [IO.File]::ReadAllText($example, $utf8), $utf8)
    # Chỉ người dùng hiện tại, SYSTEM và Administrators đọc được
    & icacls $envFile /inheritance:r /grant:r "$($env:USERNAME):F" '*S-1-5-18:F' '*S-1-5-32-544:F' | Out-Null
    Write-Host 'Đã tạo .env từ .env.example'
}
$lines = New-Object System.Collections.Generic.List[string]
[IO.File]::ReadAllLines($envFile, $utf8) | ForEach-Object { $lines.Add($_) }
# Biến có ở .env.example nhưng chưa có trong .env (nâng cấp từ phiên bản cũ)
foreach ($l in [IO.File]::ReadAllLines($example, $utf8)) {
    if ($l -match '^([A-Z_]+)=') {
        $name = $Matches[1]
        if (-not ($lines | Where-Object { $_.StartsWith("$name=") })) { $lines.Add($l); Write-Host "Đã thêm $name vào .env" }
    }
}
function Get-Value([string]$name) {
    $hit = $lines | Where-Object { $_.StartsWith("$name=") } | Select-Object -Last 1
    if ($hit) { return $hit.Substring($name.Length + 1).Trim() }
    return ''
}
function Set-Secret([string]$name, [string]$new) {
    $current = Get-Value $name
    # 'shop' / 'admin': mật khẩu mặc định của các phiên bản trước 2.4
    if ($current -and -not $current.StartsWith('change-me') -and $current -ne 'shop' -and $current -ne 'admin') { return }
    for ($i = 0; $i -lt $lines.Count; $i++) { if ($lines[$i].StartsWith("$name=")) { $lines[$i] = "$name=$new" } }
    Write-Host "Đã sinh $name"
}
# Giá trị mặc định cũ của JAVA_OPTS (trước đợt tối ưu) → thay bằng mặc định mới; tự đặt khác thì giữ nguyên
if ((Get-Value 'JAVA_OPTS') -eq '-Xms64m -Xmx320m -XX:+UseSerialGC') {
    $newOpts = ([IO.File]::ReadAllLines($example, $utf8) | Where-Object { $_.StartsWith('JAVA_OPTS=') } | Select-Object -First 1)
    for ($i = 0; $i -lt $lines.Count; $i++) { if ($lines[$i].StartsWith('JAVA_OPTS=')) { $lines[$i] = $newOpts } }
    Write-Host 'Đã cập nhật JAVA_OPTS lên cấu hình tiết kiệm RAM'
}
Set-Secret 'POSTGRES_PASSWORD' (New-Hex 24)
Set-Secret 'REDIS_PASSWORD' (New-Hex 24)
Set-Secret 'JWT_SECRET' (New-Hex 48)
Set-Secret 'MFA_KEY' ([Convert]::ToBase64String((Get-RandomBytes 32)))
Set-Secret 'ALERT_WEBHOOK_TOKEN' (New-Hex 24)
Set-Secret 'GRAFANA_PASSWORD' (New-Hex 24)
[IO.File]::WriteAllText($envFile, (($lines -join "`n") + "`n"), $utf8)
New-Item -ItemType Directory -Force -Path (Join-Path $root 'backups') | Out-Null

# ---- Dữ liệu đã có từ trước: mật khẩu nằm trong volume, đổi .env thôi thì service không đăng nhập được
# docker ghi tiến trình ra stderr; PowerShell 5.1 coi đó là lỗi nếu để 'Stop' → kiểm tra bằng mã thoát
$ErrorActionPreference = 'Continue'
docker info *> $null
if ($LASTEXITCODE -ne 0) {
    Write-Host 'Docker chưa chạy - bỏ qua bước đồng bộ mật khẩu. Nếu đã có dữ liệu cũ, hãy bật Docker rồi chạy lại script này.'
    exit 0
}
$project = 'shop-platform'
docker volume inspect "${project}_postgres-data" *> $null
if ($LASTEXITCODE -eq 0) {
    $user = Get-Value 'POSTGRES_USER'; if (-not $user) { $user = 'shop' }
    $password = Get-Value 'POSTGRES_PASSWORD'
    if ("$user$password" -notmatch '^[A-Za-z0-9_-]+$') { Write-Host 'LỖI: POSTGRES_USER/POSTGRES_PASSWORD chỉ dùng chữ, số, _ và -'; exit 1 }
    # Tạo lại container có thể vướng cổng chưa kịp nhả → thử lại vài lần
    for ($i = 0; $i -lt 3; $i++) {
        $output = (docker compose up -d --no-deps postgres 2>&1 | ForEach-Object { "$_" }) -join "`n"
        if ($LASTEXITCODE -eq 0) { break }
        Start-Sleep -Seconds 4
    }
    if ($LASTEXITCODE -ne 0) { Write-Host "LỖI: không khởi động được PostgreSQL:`n$output"; exit 1 }
    for ($i = 0; $i -lt 60; $i++) {
        docker compose exec -T postgres pg_isready -q -U $user *> $null
        if ($LASTEXITCODE -eq 0) { break }
        Start-Sleep -Seconds 1
    }
    "ALTER ROLE ""$user"" PASSWORD '$password';" | docker compose exec -T postgres psql -q -v ON_ERROR_STOP=1 -U $user -d postgres
    if ($LASTEXITCODE -ne 0) { Write-Host 'LỖI: không đổi được mật khẩu PostgreSQL'; exit 1 }
    Write-Host 'Đã đồng bộ mật khẩu PostgreSQL'
}
docker volume inspect "${project}_grafana-data" *> $null
if ($LASTEXITCODE -eq 0) {
    Get-Value 'GRAFANA_PASSWORD' | docker compose run --rm -T --no-deps --entrypoint grafana grafana cli --homepath /usr/share/grafana admin reset-admin-password --password-from-stdin *> $null
    if ($LASTEXITCODE -eq 0) { Write-Host 'Đã đồng bộ mật khẩu Grafana' } else { Write-Host 'CẢNH BÁO: chưa đổi được mật khẩu Grafana' }
}
Write-Host 'Xong. Khởi động: docker compose up -d --build'
exit 0
