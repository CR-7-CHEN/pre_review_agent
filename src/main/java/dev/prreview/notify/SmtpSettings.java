package dev.prreview.notify;

public record SmtpSettings(String host,int port,String from,String username,String password,Security security) {
    public enum Security { STARTTLS, TLS }
    @Override public String toString() { return "SmtpSettings[redacted]"; }
}
