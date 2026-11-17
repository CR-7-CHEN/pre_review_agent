package dev.prreview.admin;
public record NotificationInput(String method,String webhookUrl,String signingSecret,String recipient,boolean clearSigningSecret,SmtpInput smtp) {
    public NotificationInput(String method,String webhookUrl,String signingSecret,String recipient,boolean clearSigningSecret) {
        this(method,webhookUrl,signingSecret,recipient,clearSigningSecret,null);
    }
    @Override public String toString() { return "NotificationInput[redacted]"; }
}
