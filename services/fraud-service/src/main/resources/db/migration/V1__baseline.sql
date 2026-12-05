-- V1: schema gốc của fraud-service, sinh từ entity JPA (Hibernate, dialect PostgreSQL) khi chuyển sang Flyway.
-- Viết dạng IF NOT EXISTS: DB cũ (do ddl-auto: update tạo) chạy file này không đổi bảng nào, DB mới được tạo đủ.
-- Không có CHECK cho cột enum (thêm giá trị enum không cần migration); cuối file bỏ các CHECK đó trên DB cũ.
-- KHÔNG sửa file này sau khi đã phát hành: thay đổi schema viết thành V2__..., V3__... (xem docs/ARCHITECTURE.md §13).

create table if not exists customer_profiles (
        registered_at timestamp(6) with time zone not null,
        user_id bigint not null,
        primary key (user_id)
);

create table if not exists order_records (
        cancelled boolean not null,
        total_amount numeric(14,2) not null,
        created_at timestamp(6) with time zone not null,
        order_id bigint not null,
        user_id bigint not null,
        address_key varchar(200),
        primary key (order_id)
);

create table if not exists payment_failures (
        occurred_at timestamp(6) with time zone not null,
        order_id bigint not null,
        user_id bigint not null,
        primary key (order_id)
);

create table if not exists risk_cases (
        score integer not null,
        total_amount numeric(14,2) not null,
        created_at timestamp(6) with time zone not null,
        decided_at timestamp(6) with time zone,
        order_id bigint not null,
        user_id bigint not null,
        version bigint not null,
        level varchar(16) not null,
        status varchar(32) not null,
        review_note varchar(500),
        signals_json varchar(4000) not null,
        reviewer varchar(255),
        primary key (order_id)
);

create index if not exists idx_order_records_user
    on order_records (user_id, created_at);

create index if not exists idx_order_records_address
    on order_records (address_key, created_at);

create index if not exists idx_payment_failures_user
    on payment_failures (user_id, occurred_at);

create index if not exists idx_risk_cases_status
    on risk_cases (status, created_at);

create index if not exists idx_risk_cases_user
    on risk_cases (user_id);

-- DB cũ: Hibernate đã tạo CHECK cho cột enum (PostgreSQL đặt tên <bảng>_<cột>_check)
alter table risk_cases drop constraint if exists risk_cases_status_check;
