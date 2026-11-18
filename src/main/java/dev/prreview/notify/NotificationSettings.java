package dev.prreview.notify;
@com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown=true)
public record NotificationSettings(Method method,String recipient,SmtpSettings smtp) {
    public NotificationSettings(Method method,String recipient) {
        this(method,recipient,null);
    }
    public enum Method {
        NONE, EMAIL;
        @com.fasterxml.jackson.annotation.JsonCreator
        public static Method from(String value) {
            return "EMAIL".equals(value) ? EMAIL : NONE;
        }
    }
    @Override public String toString() { return "NotificationSettings[method="+method+", redacted]"; }
}
