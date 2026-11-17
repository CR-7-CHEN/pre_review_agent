package dev.prreview;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class Application {
    public static void main(String[] args) {
        if(java.util.Arrays.asList(args).contains("--review-dir")) {
            System.exit(dev.prreview.agent.ReviewCli.run(args));return;
        }
        SpringApplication.run(Application.class, args);
    }
}
