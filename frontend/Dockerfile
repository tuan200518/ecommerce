# Bản build JS/CSS không phụ thuộc kiến trúc → npm luôn chạy trên kiến trúc của máy build (build arm64 không cần QEMU)
FROM --platform=$BUILDPLATFORM node:20-alpine AS build
WORKDIR /app
COPY package.json package-lock.json* ./
RUN npm install --no-audit --no-fund
COPY . .
# false → ẩn nút điền sẵn tài khoản demo ở trang đăng nhập
ARG VITE_DEMO_ACCOUNTS=true
RUN npm run build

FROM nginx:1.30-alpine
# Ảnh gốc thường chậm vài bản vá so với kho Alpine (Trivy báo CRITICAL ở nginx/openssl) → cập nhật gói khi build
RUN apk upgrade --no-cache
# Thư mục templates: entrypoint của ảnh nginx thay biến môi trường rồi ghi ra /etc/nginx/conf.d/default.conf
COPY nginx.conf /etc/nginx/templates/default.conf.template
ENV NGINX_RESOLVER=127.0.0.11     GATEWAY_UPSTREAM=api-gateway:8080
COPY --from=build /app/dist /usr/share/nginx/html
EXPOSE 80
