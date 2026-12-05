-- Migration thứ hai kiểu thường gặp: thêm cột (không IF NOT EXISTS – Flyway đảm bảo chỉ chạy một lần)
alter table items add column note varchar(200);
