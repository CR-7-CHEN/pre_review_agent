package dev.prreview.review;

import dev.prreview.finding.ChangedFile;
import java.nio.file.Path;
import java.util.*;

public interface ReviewSource extends AutoCloseable {
    Path root();
    String mergeBase(String base,String head)throws Exception;
    boolean ancestor(String older,String head);
    List<ChangedFile> diff(String base,String head,int maxChars)throws Exception;
    void export(String head)throws Exception;
    Map<String,String> skipped();
    void close()throws Exception;
}
