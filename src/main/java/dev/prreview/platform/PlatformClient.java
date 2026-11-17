package dev.prreview.platform;

import dev.prreview.review.Pull;
import dev.prreview.finding.LineFinding;
import java.util.*;

public interface PlatformClient {
    record Info(Pull pull,String base,String title,String description,String sourceBranch,String targetBranch,boolean open,boolean draft,boolean fork) {
        public Map<String,Object> toolData() { return Map.of("title",title,"description",description,"sourceBranch",sourceBranch,"targetBranch",targetBranch); }
    }
    Info info(Pull pull) throws Exception;
    Map<String,Long> comments(Pull pull) throws Exception;
    long publishLine(Pull pull,LineFinding finding,String marker) throws Exception;
    long summary(Pull pull,Long id,String text) throws Exception;
}
