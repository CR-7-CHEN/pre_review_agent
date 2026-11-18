package dev.prreview.admin;

@com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown=true)
public record NotificationInput(String method,String recipient,SmtpInput smtp) {
    public NotificationInput(String method,String recipient) {
        this(method,recipient,null);
    }
    @Override public String toString() { return "NotificationInput[redacted]"; }
}
