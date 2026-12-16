package dev.prreview.admin;

public record RepoToggleInput(String repository, Boolean enabled, Boolean manageWebhook, String connectionId) {
    public boolean autoManageWebhook() { return manageWebhook == null || manageWebhook; }
}
