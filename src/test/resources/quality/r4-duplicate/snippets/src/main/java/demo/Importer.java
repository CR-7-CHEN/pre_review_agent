class Importer {
    String canonical(String email) {
        return email.trim().toLowerCase(java.util.Locale.ROOT);
    }
}
