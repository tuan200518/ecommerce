package com.shop.gateway.session;

import reactor.core.publisher.Mono;

/** Phiên đăng nhập đã bị thu hồi hay chưa. Tách interface để test không cần Redis. */
public interface SessionRevocations {

    Mono<Boolean> isRevoked(String sessionId);
}
