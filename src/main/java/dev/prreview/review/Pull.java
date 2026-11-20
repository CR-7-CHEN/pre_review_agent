package dev.prreview.review;

import dev.prreview.platform.Platform;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;

public record Pull(Platform platform, String repository, int number, String head, String gitlabOrigin) {
    public Pull {
        platform = platform == null ? Platform.GITHUB : platform;
        boolean validRepo = repository != null && repository.length() <= 256 && (
            platform == Platform.GITLAB
                ? repository.matches("[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)+")
                : repository.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")
        );
        if (!validRepo ||
            Arrays.stream(repository.split("/")).anyMatch(s -> s.equals(".") || s.equals("..")) ||
            number <= 0 || head == null || !head.matches("[a-f0-9]{40}"))
            throw new IllegalArgumentException("无效 PR 标识");
        repository = repository.toLowerCase(Locale.ROOT);
        if (gitlabOrigin != null) {
            URI origin=URI.create(gitlabOrigin);
            if (platform!=Platform.GITLAB || origin.getHost()==null || origin.getRawUserInfo()!=null ||
                    !Set.of("http","https").contains(origin.getScheme()) || !origin.getRawPath().isEmpty() ||
                    origin.getRawQuery()!=null || origin.getRawFragment()!=null)
                throw new IllegalArgumentException("无效 GitLab 实例标识");
        }
    }
    public Pull(Platform platform,String repository,int number,String head) {
        this(platform,repository,number,head,null);
    }
    public Pull(String repository, int number, String head) {
        this(Platform.GITHUB, repository, number, head);
    }
    public String key() {
        if (gitlabOrigin != null) return "gitlab@" + gitlabOrigin + "|" + repository + "!" + number;
        return platform == Platform.GITLAB ? "gitlab:" + repository + "!" + number : repository + "#" + number;
    }
    public String instanceId() {
        return UUID.nameUUIDFromBytes(gitlabOrigin.getBytes(StandardCharsets.UTF_8)).toString();
    }
    public static Pull fromKey(String key, String head) {
        if(key!=null && key.startsWith("gitlab@")) {
            int split=key.indexOf('|'), pos=key.lastIndexOf('!');
            if(split>7 && pos>split) return new Pull(Platform.GITLAB,key.substring(split+1,pos),
                Integer.parseInt(key.substring(pos+1)),head,key.substring(7,split));
        }
        if (key != null && key.startsWith("gitlab:")) {
            int pos = key.lastIndexOf('!');
            if (pos > 7) return new Pull(Platform.GITLAB, key.substring(7, pos), Integer.parseInt(key.substring(pos + 1)), head);
        }
        int pos = key == null ? -1 : key.lastIndexOf('#');
        if (pos <= 0) throw new IllegalArgumentException("无效 PR 标识");
        return new Pull(Platform.GITHUB, key.substring(0, pos), Integer.parseInt(key.substring(pos + 1)), head);
    }
    public String url() {
        if (platform == Platform.GITLAB) {
            if(gitlabOrigin==null)return repository+"!"+number;
            return gitlabOrigin + "/" + repository + "/-/merge_requests/" + number;
        }
        return "https://github.com/" + repository + "/pull/" + number;
    }
}
