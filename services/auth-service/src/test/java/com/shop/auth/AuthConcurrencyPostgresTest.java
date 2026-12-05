package com.shop.auth;

import com.shop.auth.domain.UserAccountRepository;
import com.shop.auth.security.Secrets;
import com.shop.auth.service.AuthDtos.ClientInfo;
import com.shop.auth.service.AuthDtos.Issued;
import com.shop.auth.service.AuthService;
import com.shop.auth.service.PasswordService;
import com.shop.auth.service.RevocationPublisher;
import com.shop.auth.service.SessionService;
import com.shop.common.security.Roles;
import com.shop.support.web.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Tấn công song song trên PostgreSQL thật, với pool 5 kết nối như khi chạy Docker. */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        "spring.datasource.hikari.maximum-pool-size=5",
        "spring.datasource.hikari.connection-timeout=10000",
        "shop.flyway.clean-before-migrate=true", "spring.flyway.clean-disabled=false",
        "spring.kafka.listener.auto-startup=false",
        "shop.outbox.relay-enabled=false",
        "shop.kafka.create-topics=false",
        "shop.seed.enabled=false",
        "shop.auth.jobs-enabled=false",
        "shop.auth.max-failed-logins=5",
        "shop.jwt.secret=test-secret-test-secret-test-secret-123456"
})
class AuthConcurrencyPostgresTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    AuthService auth;
    @Autowired
    SessionService sessions;
    @Autowired
    PasswordService passwords;
    @Autowired
    UserAccountRepository users;
    @Autowired
    JdbcTemplate jdbc;
    @MockitoBean
    RevocationPublisher publisher;

    private static List<HttpStatus> parallel(int n, Callable<?> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<HttpStatus>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                futures.add(pool.submit(() -> {
                    go.await();
                    try {
                        task.call();
                        return HttpStatus.OK;
                    } catch (ApiException e) {
                        return e.getStatus();
                    }
                }));
            }
            go.countDown();
            List<HttpStatus> out = new ArrayList<>();
            for (Future<HttpStatus> f : futures) {
                out.add(f.get(60, TimeUnit.SECONDS));
            }
            return out;
        } finally {
            pool.shutdownNow();
        }
    }

    /** Trước 2.4: mỗi lần sai giữ 1 kết nối và xin kết nối thứ 2 → 5 lần sai đồng thời treo cả auth-service. */
    @Test
    void manyWrongPasswordsAtOnce_doNotExhaustThePool_andLockAccurately() throws Exception {
        auth.createUser("storm@x.vn", "Secret@123", "Storm", Set.of(Roles.CUSTOMER));
        Instant start = Instant.now();
        List<HttpStatus> result = parallel(30, () -> auth.login("storm@x.vn", "wrong", ClientInfo.NONE));
        assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofSeconds(10));
        assertThat(result).containsOnly(HttpStatus.UNAUTHORIZED, HttpStatus.LOCKED).contains(HttpStatus.LOCKED);
        assertThat(users.findByEmailIgnoreCase("storm@x.vn").orElseThrow().getLockedUntil()).isNotNull();
    }

    @Test
    void sameRefreshTokenUsedInParallel_rotatesOnce_andKeepsTheSessionAlive() throws Exception {
        auth.createUser("tabs@x.vn", "Secret@123", "Tabs", Set.of(Roles.CUSTOMER));
        Issued first = auth.login("tabs@x.vn", "Secret@123", ClientInfo.NONE);
        List<String> rotated = java.util.Collections.synchronizedList(new ArrayList<>());
        List<HttpStatus> result = parallel(8, () -> {
            Issued i = sessions.refresh(first.refreshToken());
            if (i.refreshToken() != null) {
                rotated.add(i.refreshToken());
            }
            return i;
        });
        assertThat(result).containsOnly(HttpStatus.OK);
        assertThat(rotated).hasSize(1);
        assertThat(sessions.refresh(rotated.get(0)).body().accessToken()).isNotBlank();
    }

    @Test
    void oneResetLinkUsedInParallel_changesThePasswordOnce() throws Exception {
        long id = auth.createUser("reset@x.vn", "Secret@123", "Reset", Set.of(Roles.CUSTOMER)).getId();
        String token = Secrets.token();
        Instant now = Instant.now();
        jdbc.update("INSERT INTO one_time_tokens (user_id, purpose, token_hash, created_at, expires_at, attempts) VALUES (?,?,?,?,?,0)",
                id, "PASSWORD_RESET", Secrets.sha256(token), Timestamp.from(now), Timestamp.from(now.plusSeconds(600)));
        List<HttpStatus> result = parallel(8, () -> {
            passwords.reset(token, "NewPass@456");
            return null;
        });
        assertThat(result.stream().filter(HttpStatus.OK::equals)).hasSize(1);
    }
}
