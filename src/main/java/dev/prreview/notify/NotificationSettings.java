package dev.prreview.notify;
public record NotificationSettings(Method method,String webhookUrl,String signingSecret,String recipient,SmtpSettings smtp) {
    public NotificationSettings(Method method,String webhookUrl,String signingSecret,String recipient) {
        this(method,webhookUrl,signingSecret,recipient,null);
    }
    public enum Method {
        NONE, FEISHU, EMAIL;
        @com.fasterxml.jackson.annotation.JsonCreator
        public static Method from(String value) {
            return "FEISHU".equals(value) ? FEISHU : "EMAIL".equals(value) ? EMAIL : NONE;
        }
    }
    @Override public String toString() { return "NotificationSettings[method="+method+", redacted]"; }
}
