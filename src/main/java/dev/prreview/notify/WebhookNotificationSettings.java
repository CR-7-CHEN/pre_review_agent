package dev.prreview.notify;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public record WebhookNotificationSettings(
    boolean enabled,
    String url,
    AuthType authType,
    String secret,
    boolean includeEvidence
) {
    public WebhookNotificationSettings {
        url = url == null ? "" : url;
        authType = authType == null ? AuthType.STANDARD_WEBHOOKS : authType;
        secret = secret == null ? "" : secret;
    }

    public static WebhookNotificationSettings disabled() {
        return new WebhookNotificationSettings(false, "", AuthType.STANDARD_WEBHOOKS, "", false);
    }

    public enum AuthType {
        STANDARD_WEBHOOKS,
        BEARER,
        NONE;

        @JsonCreator
        public static AuthType from(String value) {
            if ("BEARER".equals(value)) return BEARER;
            if ("NONE".equals(value)) return NONE;
            return STANDARD_WEBHOOKS;
        }
    }

    @Override
    public String toString() {
        return "WebhookNotificationSettings[enabled=" + enabled + ", authType=" + authType + ", redacted]";
    }
}
