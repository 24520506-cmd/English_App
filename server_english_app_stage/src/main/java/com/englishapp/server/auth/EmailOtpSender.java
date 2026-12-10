package com.englishapp.server.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;

@Component
final class EmailOtpSender {
    private final JavaMailSender mail;
    private final String from;

    EmailOtpSender(JavaMailSender mail, @Value("${app.mail.from:}") String from) {
        this.mail = mail;
        this.from = from;
    }

    void sendQueued(String email, String code, String purpose) {
        String subject = switch (purpose) {
            case "email_verification" -> "xác thực email";
            case "password_reset" -> "khôi phục mật khẩu";
            case "contact_change" -> "đổi Gmail";
            default -> throw new IllegalArgumentException("Unsupported email OTP purpose");
        };
        send(email, code, subject);
    }

    private void send(String email, String code, String purpose) {
        if (from.isBlank()) throw new IllegalStateException("Gmail delivery is not configured");
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(from);
        message.setTo(email);
        message.setSubject("English App - Mã " + purpose);
        message.setText("Mã " + purpose + " English App của bạn là: " + code
                + "\n\nMã có hiệu lực trong 5 phút. Không chia sẻ mã này với người khác.");
        mail.send(message);
    }
}
