# syntax=docker/dockerfile:1.7
# Dockerfile dùng chung cho mọi microservice.
# Stage build KHÔNG phụ thuộc ARG SERVICE → BuildKit build reactor Maven đúng 1 lần rồi dùng lại cho mọi image service.
# --platform=$BUILDPLATFORM: file .jar không phụ thuộc kiến trúc → khi build ảnh arm64 (docker-bake.hcl) Maven vẫn chạy
# trên kiến trúc của máy build, chỉ stage cuối (vài lệnh nhẹ) phải giả lập bằng QEMU.

FROM --platform=$BUILDPLATFORM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY pom.xml ./
COPY libs libs
COPY services services
RUN --mount=type=cache,target=/root/.m2 mvn -B -q package -DskipTests

FROM eclipse-temurin:21-jre
ARG SERVICE
WORKDIR /app
RUN useradd --system --uid 1001 app \
    && mkdir -p /tmp/kafka-streams && chown app /tmp/kafka-streams
COPY --from=build /workspace/services/${SERVICE}/target/app.jar app.jar
USER app
# Cấu hình cho máy ít RAM chạy cả 19 JVM (đo ngày 03/12: RSS mỗi service giảm ~35-40%):
#   TieredStopAtLevel=1  chỉ dùng trình biên dịch C1 – code cache và bộ nhớ biên dịch nhỏ hơn nhiều; đổi lại tải nặng kéo
#                        dài thì tốn CPU hơn. Chạy thật với tải lớn: bỏ cờ này qua JAVA_OPTS.
#   Min/MaxHeapFreeRatio heap co lại sau GC thay vì giữ mức cao nhất từng dùng
#   MALLOC_ARENA_MAX=2   glibc mặc định tạo tới 8 vùng malloc mỗi nhân CPU cho các luồng → lãng phí hàng chục MB / JVM
ENV JAVA_OPTS="-Xms32m -Xmx320m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:ReservedCodeCacheSize=48m -Xss512k -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=30" \
    MALLOC_ARENA_MAX=2
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
