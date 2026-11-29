package com.shop.auth.web;

import com.shop.auth.AuthProperties;
import com.shop.auth.service.AuthDtos.ClientInfo;
import com.shop.auth.service.AuthDtos.Issued;
import com.shop.auth.service.AuthDtos.MfaSetup;
import com.shop.auth.service.AuthDtos.MfaStatus;
import com.shop.auth.service.AuthDtos.RecoveryCodes;
import com.shop.auth.service.AuthDtos.SessionDto;
import com.shop.auth.service.AuthDtos.TokenResponse;
import com.shop.auth.service.AuthDtos.UserDto;
import com.shop.auth.service.AuthService;
import com.shop.auth.service.MfaService;
import com.shop.auth.service.PasswordService;
import com.shop.auth.service.SessionService;
import com.shop.common.security.AuthHeaders;
import com.shop.common.security.AuthenticatedUser;
import com.shop.common.security.Roles;
import com.shop.support.web.Access;
import com.shop.support.web.PageResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.List;
import java.util.Set;

/**
 * Refresh token nằm trong cookie HttpOnly + SameSite=Strict, chỉ gửi tới /api/auth: JavaScript (kể cả mã XSS) không
 * đọc được và trang khác không gửi kèm được (chống CSRF).
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    static final String COOKIE = "shop_rt";
    /** Tối thiểu 8 ký tự, có chữ và số; tối đa 72 byte do giới hạn của BCrypt. */
    private static final String PASSWORD_RULE = "^(?=.*\\p{L})(?=.*\\d).{8,72}$";
    private static final String PASSWORD_MESSAGE = "Mật khẩu từ 8 đến 72 ký tự, gồm cả chữ và số";

    private final AuthService service;
    private final SessionService sessions;
    private final MfaService mfa;
    private final PasswordService passwords;
    private final AuthProperties props;

    public AuthController(AuthService service, SessionService sessions, MfaService mfa, PasswordService passwords,
                          AuthProperties props) {
        this.service = service;
        this.sessions = sessions;
        this.mfa = mfa;
        this.passwords = passwords;
        this.props = props;
    }

    public record RegisterRequest(@NotBlank @Email @Size(max = 255) String email,
                                  @NotBlank @Pattern(regexp = PASSWORD_RULE, message = PASSWORD_MESSAGE) String password,
                                  @NotBlank @Size(max = 150) String fullName,
                                  // Mã giới thiệu (tùy chọn) – Loyalty Service kiểm tra và thưởng khi đủ điều kiện
                                  @Size(max = 32) @Pattern(regexp = "^[A-Za-z0-9-]*$", message = "Mã giới thiệu không hợp lệ")
                                  String referralCode) {
    }

    public record LoginRequest(@NotBlank @Size(max = 255) String email, @NotBlank @Size(max = 200) String password) {
    }

    public record MfaLoginRequest(@NotBlank @Size(max = 100) String mfaToken, @NotBlank @Size(max = 32) String code) {
    }

    public record ForgotRequest(@NotBlank @Email @Size(max = 255) String email) {
    }

    public record ResetRequest(@NotBlank @Size(max = 100) String token,
                               @NotBlank @Pattern(regexp = PASSWORD_RULE, message = PASSWORD_MESSAGE) String password) {
    }

    public record ChangePasswordRequest(@NotBlank @Size(max = 200) String currentPassword,
                                        @NotBlank @Pattern(regexp = PASSWORD_RULE, message = PASSWORD_MESSAGE)
                                        String newPassword) {
    }

    public record TokenRequest(@NotBlank @Size(max = 100) String token) {
    }

    public record PasswordRequest(@NotBlank @Size(max = 200) String password) {
    }

    public record CodeRequest(@NotBlank @Size(max = 32) String code) {
    }

    public record DisableMfaRequest(@NotBlank @Size(max = 200) String password, @NotBlank @Size(max = 32) String code) {
    }

    public record RolesRequest(@NotEmpty Set<String> roles) {
    }

    public record StatusRequest(boolean enabled) {
    }

    // ------------------------------------------- Đăng ký, đăng nhập, phiên

    @PostMapping("/register")
    public ResponseEntity<TokenResponse> register(@Valid @RequestBody RegisterRequest req, HttpServletRequest http) {
        return respond(HttpStatus.CREATED,
                service.register(req.email(), req.password(), req.fullName(), req.referralCode(), client(http)));
    }

    @PostMapping("/login")
    public ResponseEntity<TokenResponse> login(@Valid @RequestBody LoginRequest req, HttpServletRequest http) {
        return respond(HttpStatus.OK, service.login(req.email(), req.password(), client(http)));
    }

    @PostMapping("/login/mfa")
    public ResponseEntity<TokenResponse> loginMfa(@Valid @RequestBody MfaLoginRequest req, HttpServletRequest http) {
        return respond(HttpStatus.OK, service.loginMfa(req.mfaToken(), req.code(), client(http)));
    }

    @PostMapping("/refresh")
    public ResponseEntity<TokenResponse> refresh(@CookieValue(name = COOKIE, required = false) String refreshToken) {
        return respond(HttpStatus.OK, sessions.refresh(refreshToken));
    }

    /** Thu hồi phiên phía máy chủ – access token còn hạn cũng mất hiệu lực. */
    @PostMapping("/logout")
    public ResponseEntity<Void> logout(@RequestHeader(name = AuthHeaders.SESSION_ID, required = false) String sessionId,
                                       @CookieValue(name = COOKIE, required = false) String refreshToken) {
        sessions.logout(sessionId, refreshToken);
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO)).build();
    }

    @GetMapping("/me")
    public UserDto me(AuthenticatedUser user) {
        return service.me(user.userId());
    }

    @GetMapping("/sessions")
    public List<SessionDto> sessions(AuthenticatedUser user, @RequestHeader(AuthHeaders.SESSION_ID) String current) {
        return sessions.list(user.userId(), current);
    }

    @DeleteMapping("/sessions/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revokeSession(AuthenticatedUser user, @PathVariable String id) {
        sessions.revokeOwn(user.userId(), id);
    }

    @PostMapping("/sessions/revoke-others")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revokeOthers(AuthenticatedUser user, @RequestHeader(AuthHeaders.SESSION_ID) String current) {
        sessions.revokeAll(user.userId(), current, "USER_REVOKED");
    }

    // ------------------------------------------- Mật khẩu + email

    @PostMapping("/password/change")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void changePassword(AuthenticatedUser user, @RequestHeader(AuthHeaders.SESSION_ID) String current,
                               @Valid @RequestBody ChangePasswordRequest req) {
        passwords.change(user, req.currentPassword(), req.newPassword(), current);
    }

    @PostMapping("/password/forgot")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void forgot(@Valid @RequestBody ForgotRequest req) {
        passwords.forgot(req.email());
    }

    @PostMapping("/password/reset")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void reset(@Valid @RequestBody ResetRequest req) {
        passwords.reset(req.token(), req.password());
    }

    @PostMapping("/email/verify")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void verifyEmail(@Valid @RequestBody TokenRequest req) {
        passwords.verifyEmail(req.token());
    }

    @PostMapping("/email/resend")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void resendVerification(AuthenticatedUser user) {
        passwords.resendVerification(user.userId());
    }

    // ------------------------------------------- Xác thực 2 lớp

    @GetMapping("/mfa/status")
    public MfaStatus mfaStatus(AuthenticatedUser user) {
        return mfa.status(user.userId());
    }

    @PostMapping("/mfa/setup")
    public MfaSetup mfaSetup(AuthenticatedUser user, @Valid @RequestBody PasswordRequest req) {
        return mfa.setup(user.userId(), req.password());
    }

    @PostMapping("/mfa/enable")
    public RecoveryCodes mfaEnable(AuthenticatedUser user, @RequestHeader(AuthHeaders.SESSION_ID) String current,
                                   @Valid @RequestBody CodeRequest req) {
        return mfa.enable(user, req.code(), current);
    }

    @PostMapping("/mfa/disable")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void mfaDisable(AuthenticatedUser user, @RequestHeader(AuthHeaders.SESSION_ID) String current,
                           @Valid @RequestBody DisableMfaRequest req) {
        mfa.disable(user, req.password(), req.code(), current);
    }

    // ------------------------------------------- Quản trị (ADMIN)

    @GetMapping("/users")
    public PageResponse<UserDto> users(AuthenticatedUser user, @RequestParam(required = false) String q,
                                       @RequestParam(defaultValue = "0") int page,
                                       @RequestParam(defaultValue = "20") int size) {
        Access.requireAnyRole(user, Roles.ADMIN);
        return service.list(q, page, size);
    }

    @PutMapping("/users/{id}/roles")
    public UserDto changeRoles(AuthenticatedUser user, @PathVariable long id, @Valid @RequestBody RolesRequest req) {
        Access.requireAnyRole(user, Roles.ADMIN);
        return service.changeRoles(user, id, req.roles());
    }

    @PutMapping("/users/{id}/status")
    public UserDto changeStatus(AuthenticatedUser user, @PathVariable long id, @RequestBody StatusRequest req) {
        Access.requireAnyRole(user, Roles.ADMIN);
        return service.setEnabled(user, id, req.enabled());
    }

    @PostMapping("/users/{id}/mfa/reset")
    public UserDto resetMfa(AuthenticatedUser user, @PathVariable long id) {
        Access.requireAnyRole(user, Roles.ADMIN);
        return mfa.reset(user, id);
    }

    // ------------------------------------------- Nội bộ

    private ResponseEntity<TokenResponse> respond(HttpStatus status, Issued issued) {
        ResponseEntity.BodyBuilder response = ResponseEntity.status(status).header(HttpHeaders.CACHE_CONTROL, "no-store");
        if (issued.refreshToken() != null) {
            response.header(HttpHeaders.SET_COOKIE, cookie(issued.refreshToken(), props.refreshTtl()));
        }
        return response.body(issued.body());
    }

    private String cookie(String value, Duration maxAge) {
        return ResponseCookie.from(COOKIE, value).httpOnly(true).secure(props.cookieSecure()).sameSite("Strict")
                .path("/api/auth").maxAge(maxAge).build().toString();
    }

    private static ClientInfo client(HttpServletRequest http) {
        return new ClientInfo(http.getHeader(AuthHeaders.CLIENT_IP), http.getHeader(HttpHeaders.USER_AGENT));
    }
}
