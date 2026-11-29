package com.shop.auth.service;

import com.shop.auth.AuthProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Gửi email chứa token dùng một lần. Cố ý gửi thẳng qua SMTP thay vì qua Kafka/notification-service: nếu phát sự kiện,
 * token đặt lại mật khẩu sẽ nằm dạng rõ trong bảng outbox và topic Kafka nhiều ngày.
 * <p>
 * Gửi bất đồng bộ sau khi commit → thời gian phản hồi như nhau dù email có tồn tại hay không. Token nằm sau dấu # nên
 * trình duyệt không gửi lên máy chủ (không lọt vào access log, header Referer).
 */
@Component
public class AuthMailer implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(AuthMailer.class);

    private final ObjectProvider<JavaMailSender> sender;
    private final AuthProperties props;
    private final String host;
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(500), r -> {
        Thread t = new Thread(r, "auth-mailer");
        t.setDaemon(true);
        return t;
    });

    public AuthMailer(ObjectProvider<JavaMailSender> sender, AuthProperties props,
                      @Value("${spring.mail.host:}") String host) {
        this.sender = sender;
        this.props = props;
        this.host = host;
    }

    public void sendReset(String to, String token) {
        send(to, "Đặt lại mật khẩu ShopStream", """
                Bạn (hoặc ai đó) vừa yêu cầu đặt lại mật khẩu cho tài khoản này.

                Mở liên kết sau để đặt mật khẩu mới (hết hạn sau %d phút, dùng một lần):
                %s/reset-password#token=%s

                Nếu không phải bạn, hãy bỏ qua email này – mật khẩu không thay đổi.
                """.formatted(props.resetTtl().toMinutes(), props.publicUrl(), token));
    }

    public void sendVerification(String to, String token) {
        if (!props.mailSkipPattern().isBlank() && to.matches(props.mailSkipPattern())) {
            return;
        }
        send(to, "Xác minh email ShopStream", """
                Chào mừng bạn đến với ShopStream!

                Mở liên kết sau để xác minh địa chỉ email (hết hạn sau %d giờ):
                %s/verify-email#token=%s
                """.formatted(props.verifyTtl().toHours(), props.publicUrl(), token));
    }

    public void sendNotice(String to, String subject, String text) {
        send(to, subject, text + "\n\nNếu không phải bạn, hãy đặt lại mật khẩu ngay: " + props.publicUrl()
                + "/forgot-password\n");
    }

    private void send(String to, String subject, String text) {
        Runnable job = () -> executor.execute(() -> deliver(to, subject, text));
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    submit(job);
                }
            });
        } else {
            submit(job);
        }
    }

    private static void submit(Runnable job) {
        try {
            job.run();
        } catch (java.util.concurrent.RejectedExecutionException e) {
            log.warn("Hàng đợi email đầy – bỏ một email");
        }
    }

    private void deliver(String to, String subject, String text) {
        JavaMailSender mail = host.isBlank() ? null : sender.getIfAvailable();
        if (mail == null) {
            log.warn("Chưa cấu hình SMTP – không gửi được email \"{}\"", subject);
            return;
        }
        try {
            SimpleMailMessage m = new SimpleMailMessage();
            m.setFrom(props.mailFrom());
            m.setTo(to);
            m.setSubject(subject);
            m.setText(text);
            mail.send(m);
        } catch (Exception e) {
            log.warn("Gửi email \"{}\" thất bại: {}", subject, e.getMessage()); // không log nội dung (chứa token)
        }
    }

    @Override
    public void destroy() throws InterruptedException {
        executor.shutdown();
        executor.awaitTermination(5, TimeUnit.SECONDS);
    }
}
