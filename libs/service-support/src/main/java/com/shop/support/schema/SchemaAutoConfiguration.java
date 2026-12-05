package com.shop.support.schema;

import org.flywaydb.core.Flyway;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;

/**
 * Chỉ cho test: xóa sạch schema rồi chạy lại mọi migration mỗi khi một Spring context khởi động – tương đương
 * {@code ddl-auto: create-drop} trước đây (các lớp test dùng chung một DB H2 trong bộ nhớ không thấy dữ liệu của nhau).
 * <p>
 * Phải bật CẢ HAI: {@code shop.flyway.clean-before-migrate=true} và {@code spring.flyway.clean-disabled=false}.
 * Flyway mặc định cấm clean, nên lỡ đặt thuộc tính thứ nhất ở môi trường thật thì service lỗi khi khởi động chứ
 * không xóa dữ liệu.
 */
@AutoConfiguration(before = FlywayAutoConfiguration.class)
@ConditionalOnClass(Flyway.class)
@ConditionalOnProperty(name = "shop.flyway.clean-before-migrate", havingValue = "true")
public class SchemaAutoConfiguration {

    @Bean
    FlywayMigrationStrategy cleanBeforeMigrate() {
        return flyway -> {
            flyway.clean();
            flyway.migrate();
        };
    }
}
