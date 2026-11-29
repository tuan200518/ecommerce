package com.shop.common.security;

import java.util.Set;

/** Các vai trò trong hệ thống (mục 1.3 planning). */
public final class Roles {

    public static final String CUSTOMER = "CUSTOMER";
    public static final String ADMIN = "ADMIN";
    public static final String PRODUCT_MANAGER = "PRODUCT_MANAGER";
    public static final String WAREHOUSE_MANAGER = "WAREHOUSE_MANAGER";
    public static final String ANALYST = "ANALYST";
    /** Nhân viên chăm sóc khách hàng: xử lý yêu cầu hỗ trợ / chat (Support Service). */
    public static final String SUPPORT_AGENT = "SUPPORT_AGENT";

    /**
     * Vai trò tạm trong token của nhân viên bắt buộc dùng MFA nhưng chưa thiết lập: Gateway chỉ cho gọi API thiết lập
     * MFA. Cố ý KHÔNG nằm trong {@link #ALL} để không ai được gán vai trò này.
     */
    public static final String MFA_SETUP = "MFA_SETUP";

    public static final Set<String> ALL = Set.of(CUSTOMER, ADMIN, PRODUCT_MANAGER, WAREHOUSE_MANAGER, ANALYST,
            SUPPORT_AGENT);

    private Roles() {
    }
}
