package dev.prreview.admin;

public record SmtpInput(String host,Integer port,String from,String username,String password,String security,boolean clearPassword) {
    @Override public String toString(){return "SmtpInput[redacted]";}
}
