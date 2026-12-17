package dev.prreview;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;

@SpringBootApplication(exclude = { DataSourceAutoConfiguration.class, JdbcTemplateAutoConfiguration.class })
public class Application {
    public static void main(String[] args) {
        if (java.util.Arrays.asList(args).contains("--review-dir")) {
            System.exit(dev.prreview.agent.ReviewCli.run(args));
            return;
        }
        if (java.util.Arrays.asList(args).contains("--migrate-db")) {
            System.exit(dev.prreview.storage.DatabaseConfig.runStandaloneMigration(args));
            return;
        }
        SpringApplication.run(Application.class, args);
    }
}
