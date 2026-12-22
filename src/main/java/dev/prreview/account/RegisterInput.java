package dev.prreview.account;

public record RegisterInput(Mode type, String phone, String username, String password, String teamName, String inviteCode) {
    public enum Mode { PERSONAL, CREATE_TEAM, JOIN_TEAM }
    Mode mode() { return type == null ? Mode.PERSONAL : type; }
    @Override public String toString() { return "RegisterInput[redacted]"; }
}
