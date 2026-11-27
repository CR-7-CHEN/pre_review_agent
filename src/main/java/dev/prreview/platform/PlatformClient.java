package dev.prreview.platform;

import dev.prreview.review.Pull;
import dev.prreview.finding.LineFinding;
import java.util.*;

public interface PlatformClient {
    record Info(Pull pull,String base,String title,String description,String sourceBranch,String targetBranch,boolean open,boolean draft,boolean fork) {
        public Map<String,Object> toolData() { return Map.of("title",title,"description",description,"sourceBranch",sourceBranch,"targetBranch",targetBranch); }
    }
    record LineComment(LineFinding finding,String marker,Integer oldLine) {}
    @FunctionalInterface interface PublishedCallback {
        void accept(LineComment comment,long commentId) throws Exception;
    }
    Info info(Pull pull) throws Exception;
    default String targetCommit(Info info) throws Exception { return info.base(); }
    Map<String,Long> comments(Pull pull) throws Exception;
    long publishLine(Pull pull,LineFinding finding,String marker) throws Exception;
    default long publishLine(Pull pull,LineFinding finding,String marker,Integer oldLine) throws Exception {
        return publishLine(pull,finding,marker);
    }
    default int linePublishBatchSize(Pull pull) { return 1; }
    default void publishLines(Pull pull,List<LineComment> comments,PublishedCallback onPublished) throws Exception {
        for(LineComment c:comments) {
            onPublished.accept(c,publishLine(pull,c.finding(),c.marker(),c.oldLine()));
        }
    }
    long summary(Pull pull,Long id,String text) throws Exception;

    static String inlineComment(LineFinding finding,String key) {
        return "<!-- pr-review-agent:"+key+" -->\n**["+finding.severity()+"]["+finding.rule()+"]** "
            +finding.suggestion()+"\n\n证据：\n\n"+fencedBlock(finding.evidence());
    }

    static String fencedBlock(String text) {
        String content=text==null?"":text;
        int maxTicks=0,run=0;
        for(int i=0;i<content.length();i++) {
            if(content.charAt(i)=='`') {
                if(++run>maxTicks)maxTicks=run;
            } else {
                run=0;
            }
        }
        String fence="`".repeat(Math.max(3,maxTicks+1));
        String body=content.endsWith("\n")?content:content+"\n";
        return fence+"\n"+body+fence;
    }

    class PlatformException extends RuntimeException {
        public PlatformException(String message) { super(message); }
    }
}
