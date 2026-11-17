package dev.prreview.admin;
public final class AdminException extends RuntimeException {
    private final String code;
    public AdminException(String code,String message) { super(message); this.code=code; }
    public String code() { return code; }
}
