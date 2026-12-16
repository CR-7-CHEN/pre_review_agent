package dev.prreview.admin;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public record WebhookNotificationInput(
    Boolean enabled,
    String url,
    String authType,
    String secret,
    boolean clearSecret,
    Boolean includeEvidence
) {
    @Override
    public String toString() {
        return "WebhookNotificationInput[redacted]";
    }
}
