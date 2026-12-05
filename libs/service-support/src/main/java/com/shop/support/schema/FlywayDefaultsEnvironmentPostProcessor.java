package com.shop.support.schema;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.Map;

/**
 * Mặc định Flyway cho mọi service (độ ưu tiên thấp nhất – application.yml / biến môi trường vẫn ghi đè được).
 * <ul>
 *   <li>{@code baseline-version=0} + {@code baseline-on-migrate}: DB đã có bảng nhưng chưa có lịch sử Flyway (DB tạo
 *       bởi {@code ddl-auto: update} trước đây, hoặc DB mới mà {@code SupportSchemaInitializer} đã tạo bảng outbox)
 *       được đánh mốc ở phiên bản 0, nên V1 VẪN chạy. V1 viết dạng {@code IF NOT EXISTS} nên trên DB cũ không đổi
 *       bảng nào. Mốc 1 (mặc định) sẽ bỏ qua V1 → DB mới thiếu bảng nghiệp vụ.</li>
 *   <li>{@code validate-migration-naming}: file đặt sai tên (vd. {@code V2_them_cot.sql}, thiếu một dấu gạch dưới)
 *       làm service lỗi khi khởi động thay vì bị Flyway lặng lẽ bỏ qua.</li>
 * </ul>
 */
public class FlywayDefaultsEnvironmentPostProcessor implements EnvironmentPostProcessor {

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        environment.getPropertySources().addLast(new MapPropertySource("shopFlywayDefaults", Map.of(
                "spring.flyway.baseline-on-migrate", "true",
                "spring.flyway.baseline-version", "0",
                "spring.flyway.baseline-description", "Schema có sẵn trước khi dùng Flyway",
                "spring.flyway.validate-migration-naming", "true")));
    }
}
