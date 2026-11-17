package dev.prreview.review;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import java.nio.file.*;
import java.util.*;

@Component
public class Policy {
    public final Path data;
    public final String webhookSecret, githubToken;
    public final boolean forks;
    public final int concurrency, windowSeconds, perWindow, files, lines, chars, grepLimit,
        comments, rounds, seconds, deliveriesDays, closedDays, recordsDays;
    public Policy(Environment e) {
        data=Path.of(e.getProperty("APP_DATA_DIR","./data")).toAbsolutePath().normalize();
        webhookSecret=required(e,"GITHUB_WEBHOOK_SECRET"); githubToken=required(e,"GITHUB_TOKEN");
        forks=e.getProperty("REVIEW_FORKS",Boolean.class,false);
        concurrency=integer(e,"REVIEW_CONCURRENCY",2,1); windowSeconds=integer(e,"REVIEW_WINDOW_SECONDS",300,1);
        perWindow=integer(e,"REVIEW_PER_WINDOW",3,1); files=integer(e,"REVIEW_MAX_FILES",40,1);
        lines=integer(e,"REVIEW_MAX_LINES",4000,1); chars=integer(e,"REVIEW_MAX_CHARS",24000,256);
        grepLimit=integer(e,"REVIEW_GREP_LIMIT",50,1); comments=integer(e,"REVIEW_COMMENT_LIMIT",0,0);
        rounds=integer(e,"REVIEW_MAX_ROUNDS",12,1); seconds=integer(e,"REVIEW_TIMEOUT_SECONDS",480,1);
        deliveriesDays=integer(e,"REVIEW_DELIVERY_DAYS",7,1); closedDays=integer(e,"REVIEW_CLOSED_DAYS",30,1);
        recordsDays=integer(e,"REVIEW_RECORD_DAYS",90,1);
    }
    private static String required(Environment e,String key) {
        String v=e.getProperty(key); if(v==null||v.isBlank())throw new IllegalArgumentException("缺少 "+key);return v;
    }
    private static int integer(Environment e,String key,int def,int min) {
        int v=e.getProperty(key,Integer.class,def); if(v<min)throw new IllegalArgumentException(key+" 超出范围");return v;
    }
}
