package com.shop.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shop.auth.domain.UserAccount;
import com.shop.auth.domain.UserAccountRepository;
import com.shop.auth.security.SecretCipher;
import com.shop.auth.security.Totp;
import com.shop.auth.service.AuthService;
import com.shop.auth.service.RevocationPublisher;
import com.shop.common.security.AuthHeaders;
import com.shop.common.security.JwtService;
import com.shop.common.security.Roles;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/** Phiên + refresh token, thu hồi, MFA, đổi/quên mật khẩu, xác minh email – qua HTTP như client thật. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:auth-account;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "shop.flyway.clean-before-migrate=true", "spring.flyway.clean-disabled=false",
        "spring.kafka.listener.auto-startup=false",
        "spring.mail.host=localhost",
        "shop.outbox.relay-enabled=false",
        "shop.kafka.create-topics=false",
        "shop.seed.enabled=false",
        "shop.auth.jobs-enabled=false",
        "shop.auth.max-failed-logins=4",
        "shop.auth.mfa-required-roles=ADMIN",
        "shop.auth.mfa-key=MDEyMzQ1Njc4OTAxMjM0NTY3ODkwMTIzNDU2Nzg5MDE=",
        "shop.jwt.secret=test-secret-test-secret-test-secret-123456"
})
@AutoConfigureMockMvc
class AccountSecurityTest {

    private static final String PASSWORD = "Secret@123";

    @Autowired
    MockMvc mvc;
    @Autowired
    ObjectMapper mapper;
    @Autowired
    JwtService jwt;
    @Autowired
    AuthService auth;
    @Autowired
    UserAccountRepository users;
    @Autowired
    SecretCipher cipher;
    @Autowired
    JdbcTemplate jdbc;
    @MockitoBean
    JavaMailSender mail;
    @MockitoBean
    RevocationPublisher publisher;

    private final List<String> revoked = new ArrayList<>();
    private String email;

    @BeforeEach
    void setUp() {
        email = "u" + UUID.randomUUID() + "@example.com";
        revoked.clear();
        when(publisher.publish(any())).thenAnswer(i -> revoked.addAll(i.<Collection<String>>getArgument(0)));
    }

    // ------------------------------------------------ công cụ

    private record Login(int status, JsonNode body, String access, String refresh, JwtService.VerifiedToken token) {
    }

    private Login send(MockHttpServletRequestBuilder req, Object body, String refresh) throws Exception {
        if (body != null) {
            req.contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body));
        }
        if (refresh != null) {
            req.cookie(new Cookie("shop_rt", refresh));
        }
        MockHttpServletResponse res = mvc.perform(req).andReturn().getResponse();
        res.setCharacterEncoding("UTF-8");
        JsonNode json = res.getContentAsString().isBlank() ? mapper.createObjectNode() : mapper.readTree(res.getContentAsString());
        String access = json.path("accessToken").asText("");
        Cookie c = res.getCookie("shop_rt");
        return new Login(res.getStatus(), json, access, c == null ? null : c.getValue(),
                access.isEmpty() || access.equals("null") ? null : jwt.verify(access));
    }

    /** Gắn các header mà Gateway sẽ gắn từ access token. */
    private MockHttpServletRequestBuilder as(Login who, MockHttpServletRequestBuilder req) {
        return req.header(AuthHeaders.USER_ID, who.token().user().userId())
                .header(AuthHeaders.USER_EMAIL, who.token().user().email())
                .header(AuthHeaders.USER_ROLES, String.join(",", who.token().user().roles()))
                .header(AuthHeaders.SESSION_ID, who.token().sessionId());
    }

    private Login register() throws Exception {
        Login l = send(post("/api/auth/register"), Map.of("email", email, "password", PASSWORD, "fullName", "Test"), null);
        assertThat(l.status()).isEqualTo(201);
        return l;
    }

    private Login login(String password) throws Exception {
        return send(post("/api/auth/login"), Map.of("email", email, "password", password), null);
    }

    private Login refresh(String token) throws Exception {
        return send(post("/api/auth/refresh"), null, token);
    }

    private UserAccount user() {
        return users.findByEmailIgnoreCase(email).orElseThrow();
    }

    private String code(int stepOffset) {
        return Totp.code(cipher.decrypt(user().getMfaSecret(), "user:" + user().getId()), Totp.step(Instant.now()) + stepOffset);
    }

    private List<String> enableMfa(Login who) throws Exception {
        Login setup = send(as(who, post("/api/auth/mfa/setup")), Map.of("password", PASSWORD), null);
        assertThat(setup.status()).isEqualTo(200);
        assertThat(setup.body().path("qrPath").asText()).startsWith("M");
        String secret = setup.body().path("secret").asText();
        Login on = send(as(who, post("/api/auth/mfa/enable")), Map.of("code", Totp.code(secret, Totp.step(Instant.now()))), null);
        assertThat(on.status()).isEqualTo(200);
        List<String> codes = new ArrayList<>();
        on.body().path("codes").forEach(c -> codes.add(c.asText()));
        // Giả lập thời gian trôi qua để mã của bước hiện tại dùng được trong test
        jdbc.update("UPDATE users SET mfa_last_step = 0 WHERE email = ?", email);
        return codes;
    }

    private String mailedToken(String path) {
        ArgumentCaptor<SimpleMailMessage> sent = ArgumentCaptor.forClass(SimpleMailMessage.class);
        String[] found = new String[1];
        await().untilAsserted(() -> {
            org.mockito.Mockito.verify(mail, atLeast(1)).send(sent.capture());
            found[0] = sent.getAllValues().stream()
                    .filter(m -> m.getTo() != null && m.getTo()[0].equals(email) && m.getText().contains(path + "#token="))
                    .map(m -> m.getText().replaceAll("(?s).*#token=([\\w-]+).*", "$1"))
                    .reduce((a, b) -> b).orElse(null);
            assertThat(found[0]).isNotNull();
        });
        return found[0];
    }

    private void allowNextMail() {
        jdbc.update("UPDATE one_time_tokens SET created_at = ?", Timestamp.from(Instant.now().minusSeconds(120)));
    }

    private List<String> audits() {
        return jdbc.queryForList("SELECT payload FROM outbox_events WHERE topic = 'audit-events' ORDER BY id", String.class)
                .stream().filter(p -> p.contains(email)).map(p -> {
                    try {
                        return mapper.readTree(p).path("payload").path("action").asText();
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }).toList();
    }

    // ------------------------------------------------ phiên

    @Test
    void refreshCookie_isHttpOnlyStrict_andNeverInTheBody() throws Exception {
        MockHttpServletResponse res = mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("email", email, "password", PASSWORD, "fullName", "T")))).andReturn().getResponse();
        assertThat(res.getHeader("Set-Cookie")).contains("HttpOnly", "SameSite=Strict", "Path=/api/auth");
        assertThat(res.getContentAsString()).doesNotContain(res.getCookie("shop_rt").getValue());
        assertThat(jdbc.queryForList("SELECT refresh_hash FROM user_sessions", String.class))
                .noneMatch(h -> res.getCookie("shop_rt").getValue().contains(h));
    }

    @Test
    void refresh_rotates_toleratesParallelTabs_andDetectsTheft() throws Exception {
        Login first = register();
        Login second = refresh(first.refresh());
        assertThat(second.status()).isEqualTo(200);
        assertThat(second.refresh()).isNotEqualTo(first.refresh());
        assertThat(second.token().sessionId()).isEqualTo(first.token().sessionId());

        // Tab thứ hai gửi token cũ ngay sau đó: vẫn được, nhưng không nhận refresh token mới
        Login otherTab = refresh(first.refresh());
        assertThat(otherTab.status()).isEqualTo(200);
        assertThat(otherTab.refresh()).isNull();

        // Dùng lại token cũ sau thời gian ân hạn = bị đánh cắp → thu hồi cả phiên, kể cả token mới nhất
        jdbc.update("UPDATE user_sessions SET rotated_at = ? WHERE id = ?",
                Timestamp.from(Instant.now().minusSeconds(60)), first.token().sessionId());
        assertThat(refresh(first.refresh()).status()).isEqualTo(401);
        assertThat(refresh(second.refresh()).status()).isEqualTo(401);
        assertThat(revoked).containsExactly(first.token().sessionId());
        assertThat(audits()).contains("SESSION_REUSE_DETECTED");
    }

    @Test
    void forgedExpiredOrMissingRefreshTokens_areRejected() throws Exception {
        Login l = register();
        String sid = l.token().sessionId();
        for (String bad : new String[]{null, "", "x", ".", sid, sid + ".", sid + ".wrong", UUID.randomUUID() + ".abc"}) {
            assertThat(refresh(bad).status()).as(String.valueOf(bad)).isEqualTo(401);
        }
        assertThat(refresh(l.refresh()).status()).as("đoán sai không làm hỏng phiên thật").isEqualTo(200);
        jdbc.update("UPDATE user_sessions SET expires_at = ? WHERE id = ?", Timestamp.from(Instant.now().minusSeconds(1)), sid);
        assertThat(refresh(l.refresh()).status()).isEqualTo(401);
    }

    @Test
    void logout_revokesTheSession_alsoWhenAccessTokenHasExpired() throws Exception {
        Login a = register();
        assertThat(send(as(a, post("/api/auth/logout")), null, null).status()).isEqualTo(204);
        assertThat(revoked).containsExactly(a.token().sessionId());
        assertThat(refresh(a.refresh()).status()).isEqualTo(401);

        Login b = login(PASSWORD);
        // Không có access token: chỉ refresh token ĐÚNG mới đăng xuất được phiên
        send(post("/api/auth/logout"), null, b.token().sessionId() + ".wrong");
        assertThat(revoked).doesNotContain(b.token().sessionId());
        send(post("/api/auth/logout"), null, b.refresh());
        assertThat(revoked).contains(b.token().sessionId());
    }

    @Test
    void usersManageOnlyTheirOwnSessions() throws Exception {
        Login a1 = register();
        Login a2 = login(PASSWORD);
        String victim = a1.token().sessionId();
        email = "other" + UUID.randomUUID() + "@example.com";
        Login b = register();
        assertThat(send(as(b, delete("/api/auth/sessions/" + victim)), null, null).status()).isEqualTo(404);
        assertThat(revoked).isEmpty();
        assertThat(send(as(a2, get("/api/auth/sessions")), null, null).body()).hasSize(2);
        assertThat(send(as(a2, post("/api/auth/sessions/revoke-others")), null, null).status()).isEqualTo(204);
        assertThat(revoked).containsExactly(victim);
    }

    @Test
    void disablingOrChangingRoles_revokesEverySession() throws Exception {
        Login l = register();
        Login admin = adminToken();
        long id = user().getId();
        send(as(admin, put("/api/auth/users/" + id + "/roles")), Map.of("roles", List.of("CUSTOMER", "ANALYST")), null);
        assertThat(revoked).containsExactly(l.token().sessionId());
        Login again = login(PASSWORD);
        send(as(admin, put("/api/auth/users/" + id + "/status")), Map.of("enabled", false), null);
        assertThat(revoked).contains(again.token().sessionId());
        assertThat(refresh(again.refresh()).status()).isEqualTo(401);
        // MFA_SETUP không phải vai trò có thể gán
        assertThat(send(as(admin, put("/api/auth/users/" + id + "/roles")), Map.of("roles", List.of("MFA_SETUP")), null).status())
                .isEqualTo(400);
    }

    private Login adminToken() {
        String token = jwt.issue(999_999, "boss@shop.local", Set.of(Roles.ADMIN), "boss-session");
        return new Login(200, null, token, null, jwt.verify(token));
    }

    // ------------------------------------------------ mật khẩu + email

    @Test
    void weakPasswords_areRejected() throws Exception {
        for (String weak : new String[]{"short1", "onlyletters", "1234567890", "a1" + "x".repeat(71)}) {
            assertThat(send(post("/api/auth/register"), Map.of("email", email, "password", weak, "fullName", "T"), null).status())
                    .as(weak).isEqualTo(400);
        }
    }

    @Test
    void changePassword_requiresCurrentOne_keepsThisDevice_signsOutOthers() throws Exception {
        Login here = register();
        Login elsewhere = login(PASSWORD);
        assertThat(send(as(here, post("/api/auth/password/change")),
                Map.of("currentPassword", "nope", "newPassword", "NewPass@456"), null).status()).isEqualTo(400);
        assertThat(send(as(here, post("/api/auth/password/change")),
                Map.of("currentPassword", PASSWORD, "newPassword", "NewPass@456"), null).status()).isEqualTo(204);
        assertThat(revoked).containsExactly(elsewhere.token().sessionId());
        assertThat(refresh(here.refresh()).status()).isEqualTo(200);
        assertThat(login(PASSWORD).status()).isEqualTo(401);
        assertThat(login("NewPass@456").status()).isEqualTo(200);
    }

    @Test
    void guessingTheCurrentPassword_locksTheAccount() throws Exception {
        Login l = register();
        for (int i = 0; i < 3; i++) {
            assertThat(send(as(l, post("/api/auth/password/change")),
                    Map.of("currentPassword", "guess" + i, "newPassword", "NewPass@456"), null).status()).isEqualTo(400);
        }
        assertThat(send(as(l, post("/api/auth/password/change")),
                Map.of("currentPassword", "guess4", "newPassword", "NewPass@456"), null).status()).isEqualTo(423);
        assertThat(login(PASSWORD).status()).isEqualTo(423);
    }

    @Test
    void forgotPassword_singleUseLink_signsOutEverywhere_andHidesUnknownEmails() throws Exception {
        Login l = register();
        assertThat(send(post("/api/auth/password/forgot"), Map.of("email", "nobody@example.com"), null).status()).isEqualTo(202);
        assertThat(send(post("/api/auth/password/forgot"), Map.of("email", email.toUpperCase()), null).status()).isEqualTo(202);
        String token = mailedToken("/reset-password");
        assertThat(jdbc.queryForList("SELECT token_hash FROM one_time_tokens", String.class)).doesNotContain(token);
        assertThat(jdbc.queryForList("SELECT payload FROM outbox_events", String.class)).noneMatch(p -> p.contains(token));

        assertThat(send(post("/api/auth/password/reset"), Map.of("token", token, "password", "weak"), null).status()).isEqualTo(400);
        assertThat(send(post("/api/auth/password/reset"), Map.of("token", token, "password", "Reset@789"), null).status()).isEqualTo(204);
        assertThat(revoked).containsExactly(l.token().sessionId());
        assertThat(send(post("/api/auth/password/reset"), Map.of("token", token, "password", "Again@789"), null).status()).isEqualTo(400);
        assertThat(login("Reset@789").status()).isEqualTo(200);
        assertThat(login(PASSWORD).status()).isEqualTo(401);
    }

    @Test
    void resetLink_expires_isReplacedByNewerOne_andCannotBeUsedForOtherPurpose() throws Exception {
        register();
        String verify = mailedToken("/verify-email");
        assertThat(send(post("/api/auth/password/reset"), Map.of("token", verify, "password", "Reset@789"), null).status()).isEqualTo(400);

        send(post("/api/auth/password/forgot"), Map.of("email", email), null);
        String first = mailedToken("/reset-password");
        allowNextMail();
        send(post("/api/auth/password/forgot"), Map.of("email", email), null);
        await().until(() -> !mailedToken("/reset-password").equals(first));
        assertThat(send(post("/api/auth/password/reset"), Map.of("token", first, "password", "Reset@789"), null).status()).isEqualTo(400);

        String second = mailedToken("/reset-password");
        jdbc.update("UPDATE one_time_tokens SET expires_at = ?", Timestamp.from(Instant.now().minusSeconds(1)));
        assertThat(send(post("/api/auth/password/reset"), Map.of("token", second, "password", "Reset@789"), null).status()).isEqualTo(400);
        assertThat(login(PASSWORD).status()).isEqualTo(200);
    }

    @Test
    void emailVerification_existingAccountsCountAsVerified_simulatorGetsNoMail() throws Exception {
        Login l = register();
        assertThat(l.body().path("user").path("emailVerified").asBoolean()).isFalse();
        String token = mailedToken("/verify-email");
        assertThat(send(post("/api/auth/email/verify"), Map.of("token", token), null).status()).isEqualTo(204);
        assertThat(user().isEmailVerified()).isTrue();
        assertThat(send(post("/api/auth/email/verify"), Map.of("token", token), null).status()).isEqualTo(400);

        // Tài khoản tạo trước 2.4 (cột NULL)
        email = "legacy" + UUID.randomUUID() + "@example.com";
        auth.createUser(email, PASSWORD, "Cũ", Set.of(Roles.CUSTOMER));
        assertThat(login(PASSWORD).body().path("user").path("emailVerified").asBoolean()).isTrue();

        // Khách ảo của simulator: không gửi email (mẫu mặc định trong application.yml)
        List<String> recipients = new ArrayList<>();
        doAnswer(i -> recipients.add(i.<SimpleMailMessage>getArgument(0).getTo()[0])).when(mail).send(any(SimpleMailMessage.class));
        email = "sim.1764400000000.42@shop.local";
        register();
        String marker = email;
        email = "last" + UUID.randomUUID() + "@example.com";
        register();
        await().until(() -> recipients.contains(email));
        assertThat(recipients).doesNotContain(marker);
    }

    // ------------------------------------------------ MFA

    @Test
    void mfaLogin_needsBothFactors_andEachCodeWorksOnce() throws Exception {
        Login l = register();
        enableMfa(l);
        Login step1 = login(PASSWORD);
        assertThat(step1.status()).isEqualTo(200);
        assertThat(step1.token()).as("mật khẩu đúng chưa đủ để có token").isNull();
        assertThat(step1.refresh()).isNull();
        String challenge = step1.body().path("mfaToken").asText();

        assertThat(send(post("/api/auth/login/mfa"), Map.of("mfaToken", challenge, "code", "000000"), null).status()).isEqualTo(400);
        String code = code(0);
        Login ok = send(post("/api/auth/login/mfa"), Map.of("mfaToken", challenge, "code", code), null);
        assertThat(ok.status()).isEqualTo(200);
        assertThat(ok.refresh()).isNotNull();
        assertThat(send(post("/api/auth/login/mfa"), Map.of("mfaToken", challenge, "code", code(1)), null).status())
                .as("thử thách chỉ dùng một lần").isEqualTo(401);

        // Mã vừa bị nhìn trộm không dùng lại được trong lần đăng nhập khác
        String next = login(PASSWORD).body().path("mfaToken").asText();
        assertThat(send(post("/api/auth/login/mfa"), Map.of("mfaToken", next, "code", code), null).status()).isEqualTo(400);
    }

    @Test
    void recoveryCode_replacesThePhone_once() throws Exception {
        Login l = register();
        List<String> codes = enableMfa(l);
        assertThat(codes).hasSize(10).doesNotHaveDuplicates();
        String t1 = login(PASSWORD).body().path("mfaToken").asText();
        assertThat(send(post("/api/auth/login/mfa"),
                Map.of("mfaToken", t1, "code", codes.get(0).toLowerCase()), null).status()).isEqualTo(200);
        String t2 = login(PASSWORD).body().path("mfaToken").asText();
        assertThat(send(post("/api/auth/login/mfa"), Map.of("mfaToken", t2, "code", codes.get(0)), null).status()).isEqualTo(400);
        assertThat(send(as(l, get("/api/auth/mfa/status")), null, null).body().path("recoveryCodesLeft").asInt()).isEqualTo(9);
    }

    @Test
    void guessingMfaCodes_locksTheAccount_evenWhenRestartingTheLogin() throws Exception {
        Login l = register();
        enableMfa(l);
        int status = 0;
        for (int i = 0; i < 4; i++) {
            // Đăng nhập lại trước mỗi lần đoán: không được đặt lại bộ đếm
            String t = login(PASSWORD).body().path("mfaToken").asText();
            status = send(post("/api/auth/login/mfa"), Map.of("mfaToken", t, "code", "00000" + i), null).status();
        }
        assertThat(status).isEqualTo(423);
        assertThat(login(PASSWORD).status()).isEqualTo(423);
    }

    @Test
    void mfaSetup_needsPassword_secretIsEncrypted_andDisablingNeedsBothFactors() throws Exception {
        Login l = register();
        assertThat(send(as(l, post("/api/auth/mfa/setup")), Map.of("password", "wrong"), null).status()).isEqualTo(400);
        enableMfa(l);
        String secret = cipher.decrypt(user().getMfaSecret(), "user:" + user().getId());
        assertThat(user().getMfaSecret()).doesNotContain(secret);
        assertThat(send(as(l, post("/api/auth/mfa/disable")), Map.of("password", PASSWORD, "code", "000000"), null).status()).isEqualTo(400);
        assertThat(send(as(l, post("/api/auth/mfa/disable")), Map.of("password", "wrong", "code", code(0)), null).status()).isEqualTo(400);
        assertThat(send(as(l, post("/api/auth/mfa/disable")), Map.of("password", PASSWORD, "code", code(0)), null).status()).isEqualTo(204);
        assertThat(user().isMfaEnabled()).isFalse();
        assertThat(login(PASSWORD).token()).isNotNull();
        assertThat(audits()).contains("MFA_ENABLED", "MFA_DISABLED");
    }

    @Test
    void passwordReset_doesNotBypassMfa() throws Exception {
        Login l = register();
        enableMfa(l);
        send(post("/api/auth/password/forgot"), Map.of("email", email), null);
        Login reset = send(post("/api/auth/password/reset"),
                Map.of("token", mailedToken("/reset-password"), "password", "Reset@789"), null);
        assertThat(reset.status()).isEqualTo(204);
        assertThat(reset.refresh()).isNull();
        Login after = login("Reset@789");
        assertThat(after.token()).isNull();
        assertThat(after.body().path("mfaToken").asText()).isNotBlank();
    }

    @Test
    void staffWithMandatoryMfa_onlyGetsSetupToken_untilEnabled_andCannotDisable() throws Exception {
        auth.createUser(email, PASSWORD, "Admin", Set.of(Roles.ADMIN));
        Login l = login(PASSWORD);
        assertThat(l.body().path("mfaSetupRequired").asBoolean()).isTrue();
        assertThat(l.token().user().roles()).containsExactly(Roles.MFA_SETUP);
        assertThat(refresh(l.refresh()).token().user().roles()).containsExactly(Roles.MFA_SETUP);
        enableMfa(l);
        Login full = refresh(refresh(l.refresh()).refresh() == null ? l.refresh() : l.refresh());
        assertThat(full.token().user().roles()).containsExactly(Roles.ADMIN);
        assertThat(send(as(full, post("/api/auth/mfa/disable")), Map.of("password", PASSWORD, "code", code(0)), null).status())
                .isEqualTo(403);
        // ADMIN khác gỡ MFA cho người mất điện thoại; không tự gỡ cho chính mình
        long id = user().getId();
        assertThat(send(as(full, post("/api/auth/users/" + id + "/mfa/reset")), null, null).status()).isEqualTo(400);
        assertThat(send(as(adminToken(), post("/api/auth/users/" + id + "/mfa/reset")), null, null).status()).isEqualTo(200);
        assertThat(revoked).contains(l.token().sessionId());
        assertThat(audits()).contains("MFA_RESET");
    }
}
