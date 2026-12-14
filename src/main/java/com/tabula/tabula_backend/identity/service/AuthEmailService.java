package com.tabula.tabula_backend.identity.service;

import com.tabula.tabula_backend.identity.config.AuthProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;

@Service
public class AuthEmailService {
    private static final Logger log = LoggerFactory.getLogger(AuthEmailService.class);

    private final ObjectProvider<JavaMailSender> mailSenderProvider;
    private final AuthProperties properties;
    private final Environment environment;

    public AuthEmailService(ObjectProvider<JavaMailSender> mailSenderProvider,
                            AuthProperties properties, Environment environment) {
        this.mailSenderProvider = mailSenderProvider;
        this.properties = properties;
        this.environment = environment;
    }

    public void sendRegistrationCode(String email, String name, String code, int ttlMinutes) {
        String subject = "Tabula — Código de verificação de conta";
        String body = "Olá, " + name + "!\n\n"
                + "Use o código abaixo para confirmar a criação da sua conta no Tabula:\n\n"
                + "    " + code + "\n\n"
                + "Este código expira em " + ttlMinutes + " minutos.\n"
                + "Se você não solicitou este cadastro, ignore este e-mail.";
        deliver(email, subject, body, "REGISTER", code);
    }

    public void sendPasswordResetCode(String email, String name, String code, int ttlMinutes) {
        String subject = "Tabula — Código para redefinir sua senha";
        String body = "Olá, " + name + "!\n\n"
                + "Use o código abaixo para redefinir sua senha no Tabula:\n\n"
                + "    " + code + "\n\n"
                + "Este código expira em " + ttlMinutes + " minutos.\n"
                + "Se você não solicitou a redefinição, ignore este e-mail.";
        deliver(email, subject, body, "RESET_PASSWORD", code);
    }

    private void deliver(String to, String subject, String body, String purpose, String code) {
        String smtpHost = environment.getProperty("spring.mail.host", "");
        JavaMailSender sender = mailSenderProvider.getIfAvailable();
        if (smtpHost.isBlank() || sender == null) {
            log.info("[AUTH-EMAIL-DEV] SMTP não configurado. purpose={} to={} code={}", purpose, to, code);
            return;
        }
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(properties.getMailFrom());
        message.setTo(to);
        message.setSubject(subject);
        message.setText(body);
        sender.send(message);
    }
}
