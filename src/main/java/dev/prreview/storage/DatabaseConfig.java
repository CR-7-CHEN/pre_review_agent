package dev.prreview.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Path;

@Configuration
public class DatabaseConfig {
    private static final Logger LOG = LoggerFactory.getLogger(DatabaseConfig.class);

    @Bean(destroyMethod = "close")
    @ConditionalOnExpression("!'${DB_URL:${spring.datasource.url:}}'.trim().isEmpty()")
    public HikariDataSource appDataSource(Environment env) {
        String url = firstNonBlank(env.getProperty("DB_URL"), env.getProperty("spring.datasource.url"));
        String username = firstNonBlank(env.getProperty("DB_USERNAME"), env.getProperty("spring.datasource.username"));
        String password = firstNonBlank(env.getProperty("DB_PASSWORD"), env.getProperty("spring.datasource.password"));
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        if (!username.isEmpty()) config.setUsername(username);
        if (!password.isEmpty()) config.setPassword(password);
        config.setPoolName("pr-review-db");
        config.setMinimumIdle(1);
        config.setMaximumPoolSize(Math.max(4, env.getProperty("DB_MAX_POOL_SIZE", Integer.class, 10)));
        config.setConnectionTimeout(10_000L);
        config.setIdleTimeout(300_000L);
        config.setMaxLifetime(1_800_000L);
        return new HikariDataSource(config);
    }

    @Bean
    @ConditionalOnExpression("!'${DB_URL:${spring.datasource.url:}}'.trim().isEmpty()")
    public DatabaseStore databaseStore(DataSource dataSource, ObjectMapper mapper, Environment env) throws IOException {
        DatabaseStore store = new DatabaseStore(dataSource, mapper);
        store.initializeSchema();
        boolean autoMigrate = env.getProperty("APP_DB_AUTO_MIGRATE", Boolean.class, true);
        if (autoMigrate) {
            Path dataDir = Path.of(env.getProperty("APP_DATA_DIR", "./data"));
            DataDirectoryMigrator.migrateIfPresent(dataDir, store, mapper);
        }
        LOG.info("MySQL 数据库存储已就绪");
        return store;
    }

    public static int runStandaloneMigration(String[] args) {
        String url = firstNonBlank(System.getenv("DB_URL"), System.getProperty("DB_URL"));
        String username = firstNonBlank(System.getenv("DB_USERNAME"), System.getProperty("DB_USERNAME"));
        String password = firstNonBlank(System.getenv("DB_PASSWORD"), System.getProperty("DB_PASSWORD"));
        String dataDirRaw = firstNonBlank(System.getenv("APP_DATA_DIR"), System.getProperty("APP_DATA_DIR"));
        if (dataDirRaw.isEmpty()) dataDirRaw = "./data";
        if (url.isEmpty()) {
            System.err.println("错误：请通过环境变量 DB_URL 指定数据库连接地址。");
            return 1;
        }
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        if (!username.isEmpty()) config.setUsername(username);
        if (!password.isEmpty()) config.setPassword(password);
        config.setMinimumIdle(1);
        config.setMaximumPoolSize(2);
        config.setConnectionTimeout(15_000L);
        try (HikariDataSource ds = new HikariDataSource(config)) {
            ObjectMapper mapper = new ObjectMapper();
            DatabaseStore store = new DatabaseStore(ds, mapper);
            store.initializeSchema();
            var report = DataDirectoryMigrator.migrateIfPresent(Path.of(dataDirRaw), store, mapper);
            var counts = store.tableCounts();
            System.out.println("迁移完成：" + report);
            System.out.println("当前各表行数：" + counts);
            return 0;
        } catch (Exception e) {
            System.err.println("迁移失败：" + e.getMessage());
            return 1;
        }
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) return a.trim();
        if (b != null && !b.isBlank()) return b.trim();
        return "";
    }
}
