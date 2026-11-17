package dev.prreview.review;

public record Pull(String repository, int number, String head) {
    public Pull {
        if (repository == null || !repository.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+") ||
            java.util.Arrays.stream(repository.split("/")).anyMatch(s -> s.equals(".") || s.equals("..")) ||
            number <= 0 || head == null || !head.matches("[a-f0-9]{40}"))
            throw new IllegalArgumentException("无效 PR 标识");
        repository = repository.toLowerCase(java.util.Locale.ROOT);
    }
    public String key(){return repository + "#" + number;}
    public String url(){return "https://github.com/" + repository + "/pull/" + number;}
}
