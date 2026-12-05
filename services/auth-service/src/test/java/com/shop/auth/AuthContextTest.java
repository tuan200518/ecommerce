package com.shop.auth;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

/** Smoke test: toàn bộ cấu hình Spring khởi tạo được (H2 thay PostgreSQL, không cần Kafka broker). */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:auth;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "shop.flyway.clean-before-migrate=true", "spring.flyway.clean-disabled=false",
        "spring.kafka.listener.auto-startup=false",
        "shop.outbox.relay-enabled=false",
        "shop.kafka.create-topics=false",
        "shop.auth.jobs-enabled=false",
        "shop.jwt.secret=test-secret-test-secret-test-secret-123456",
        "shop.seed.demo-customers=2"
})
class AuthContextTest {

    @Test
    void contextLoads() {
    }
}
