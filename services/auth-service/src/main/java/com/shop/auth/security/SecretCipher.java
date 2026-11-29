package com.shop.auth.security;

import com.shop.auth.AuthProperties;
import com.shop.support.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Base64;

/**
 * Mã hóa bí mật TOTP trước khi lưu CSDL (AES-256-GCM). Khác mật khẩu, bí mật TOTP phải giải mã được để kiểm tra mã,
 * nên khóa nằm ngoài CSDL (biến môi trường MFA_KEY): lộ bản sao lưu CSDL không đủ để vượt qua MFA.
 */
@Component
public class SecretCipher {

    private static final int IV = 12;
    private final SecretKeySpec key;

    public SecretCipher(AuthProperties props) {
        if (props.mfaKey().isBlank()) {
            this.key = null;
            return;
        }
        byte[] raw = Base64.getDecoder().decode(props.mfaKey());
        if (raw.length != 32) {
            throw new IllegalArgumentException("MFA_KEY phải là 32 byte mã hóa base64 (chạy scripts/init-env để sinh)");
        }
        this.key = new SecretKeySpec(raw, "AES");
    }

    /** @param context gắn bản mã với chủ sở hữu (AAD) – chép bản mã sang tài khoản khác sẽ không giải mã được */
    public String encrypt(String plain, String context) {
        try {
            byte[] iv = Secrets.bytes(IV);
            byte[] sealed = cipher(Cipher.ENCRYPT_MODE, iv, context).doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] out = Arrays.copyOf(iv, IV + sealed.length);
            System.arraycopy(sealed, 0, out, IV, sealed.length);
            return Base64.getEncoder().encodeToString(out);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public String decrypt(String stored, String context) {
        try {
            byte[] all = Base64.getDecoder().decode(stored);
            return new String(cipher(Cipher.DECRYPT_MODE, Arrays.copyOf(all, IV), context)
                    .doFinal(all, IV, all.length - IV), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Không giải mã được bí mật MFA – MFA_KEY đã bị đổi?", e);
        }
    }

    private Cipher cipher(int mode, byte[] iv, String context) throws GeneralSecurityException {
        if (key == null) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "Máy chủ chưa cấu hình khóa MFA (MFA_KEY)");
        }
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(mode, key, new GCMParameterSpec(128, iv));
        c.updateAAD(context.getBytes(StandardCharsets.UTF_8));
        return c;
    }
}
