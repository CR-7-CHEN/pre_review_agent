package dev.prreview.admin;
public record ProbeResult(boolean ok,String code,String message) {
    public static ProbeResult success(String message) { return new ProbeResult(true,"OK",message); }
    public static ProbeResult failure(String code,String message) { return new ProbeResult(false,code,message); }
}
