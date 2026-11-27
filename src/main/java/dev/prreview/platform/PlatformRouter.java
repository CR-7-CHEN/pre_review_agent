package dev.prreview.platform;

import dev.prreview.finding.LineFinding;
import dev.prreview.review.Pull;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

@Component
@Primary
public class PlatformRouter implements PlatformClient {
    private final GitHubClient github;
    private final GitLabClient gitlab;

    public PlatformRouter(GitHubClient github, GitLabClient gitlab) {
        this.github = github;
        this.gitlab = gitlab;
    }

    private PlatformClient target(Pull pull) {
        return pull.platform() == Platform.GITLAB ? gitlab : github;
    }

    @Override
    public Info info(Pull pull) throws Exception { return target(pull).info(pull); }

    @Override
    public String targetCommit(Info info) throws Exception { return target(info.pull()).targetCommit(info); }

    @Override
    public Map<String, Long> comments(Pull pull) throws Exception { return target(pull).comments(pull); }

    @Override
    public long publishLine(Pull pull, LineFinding finding, String marker) throws Exception {
        return target(pull).publishLine(pull, finding, marker);
    }

    @Override
    public long publishLine(Pull pull, LineFinding finding, String marker, Integer oldLine) throws Exception {
        return target(pull).publishLine(pull, finding, marker, oldLine);
    }

    @Override
    public int linePublishBatchSize(Pull pull) {
        return target(pull).linePublishBatchSize(pull);
    }

    @Override
    public void publishLines(Pull pull, List<LineComment> comments, PublishedCallback onPublished) throws Exception {
        target(pull).publishLines(pull, comments, onPublished);
    }

    @Override
    public long summary(Pull pull, Long id, String text) throws Exception {
        return target(pull).summary(pull, id, text);
    }
}
