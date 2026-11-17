class Email {
    static String canonical(String email) {
        return email.trim().toLowerCase(java.util.Locale.ROOT);
    }
}
