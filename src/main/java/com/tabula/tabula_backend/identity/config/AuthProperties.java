package com.tabula.tabula_backend.identity.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "tabula.auth")
public class AuthProperties {
    private String googleClientId = "";
    private boolean allowSelfRegistration = true;
    private String mailFrom = "no-reply@tabula.local";
    private int codeTtlMinutes = 10;

    public String getGoogleClientId() {
        return googleClientId;
    }

    public void setGoogleClientId(String googleClientId) {
        this.googleClientId = googleClientId == null ? "" : googleClientId.strip();
    }

    public boolean isGoogleEnabled() {
        return googleClientId != null && !googleClientId.isBlank();
    }

    public boolean isAllowSelfRegistration() {
        return allowSelfRegistration;
    }

    public void setAllowSelfRegistration(boolean allowSelfRegistration) {
        this.allowSelfRegistration = allowSelfRegistration;
    }

    public String getMailFrom() {
        return mailFrom;
    }

    public void setMailFrom(String mailFrom) {
        this.mailFrom = (mailFrom == null || mailFrom.isBlank()) ? "no-reply@tabula.local" : mailFrom.strip();
    }

    public int getCodeTtlMinutes() {
        return codeTtlMinutes > 0 ? codeTtlMinutes : 10;
    }

    public void setCodeTtlMinutes(int codeTtlMinutes) {
        this.codeTtlMinutes = codeTtlMinutes;
    }
}
