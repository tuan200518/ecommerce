package com.shop.common.security;

/**
 * Danh sách phiên bị thu hồi dùng chung qua Redis: Auth Service ghi, API Gateway đọc ở mỗi request.
 * Khóa chỉ cần tồn tại trong thời gian sống của access token – sau đó token tự hết hạn.
 */
public final class SessionRevocation {

    public static String key(String sessionId) {
        return "auth:revoked-session:" + sessionId;
    }

    private SessionRevocation() {
    }
}
