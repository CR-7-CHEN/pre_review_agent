package dev.prreview.storage;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.sql.*;
import java.util.UUID;

/**
 * 测试用数据库。默认是内存中的 H2；设置 TEST_MYSQL_URL（如 jdbc:mysql://host:3306/）、TEST_MYSQL_USERNAME、
 * TEST_MYSQL_PASSWORD 后改用真实 MySQL：只使用自己新建的随机名临时库，关闭时整库删除，不接触已有的库。
 */
public final class TestDatabase implements AutoCloseable {
    private static final String PREFIX = "pr_review_tmp_";
    private static final String SERVER = System.getenv("TEST_MYSQL_URL");

    private final String name = PREFIX + UUID.randomUUID().toString().replace("-", "");
    private HikariDataSource source;

    public TestDatabase() throws SQLException {
        if (mysql()) server("CREATE DATABASE `" + name + "` CHARACTER SET utf8mb4");
    }

    public static boolean mysql() { return SERVER != null && !SERVER.isBlank(); }

    public String url() {
        if (!mysql()) return "jdbc:h2:mem:" + name + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        int query = SERVER.indexOf('?');
        String base = query < 0 ? SERVER : SERVER.substring(0, query);
        return (base.endsWith("/") ? base : base + "/") + name + (query < 0 ? "" : SERVER.substring(query));
    }

    public String username() { return mysql() ? System.getenv("TEST_MYSQL_USERNAME") : "sa"; }
    public String password() { return mysql() ? System.getenv("TEST_MYSQL_PASSWORD") : ""; }

    public synchronized HikariDataSource source() {
        if (source == null) {
            HikariConfig cfg = new HikariConfig();
            cfg.setJdbcUrl(url());
            cfg.setUsername(username());
            cfg.setPassword(password());
            cfg.setMaximumPoolSize(3);
            source = new HikariDataSource(cfg);
        }
        return source;
    }

    /** 清空成一个全新的库。 */
    public void recreate() throws SQLException {
        if (mysql()) {
            server("DROP DATABASE `" + name + "`");
            server("CREATE DATABASE `" + name + "` CHARACTER SET utf8mb4");
            source.getHikariPoolMXBean().softEvictConnections();
        } else {
            try (Connection c = source().getConnection(); Statement s = c.createStatement()) { s.execute("DROP ALL OBJECTS"); }
        }
    }

    @Override public void close() throws SQLException {
        if (source != null) source.close();
        if (mysql()) server("DROP DATABASE IF EXISTS `" + name + "`");
    }

    private void server(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(SERVER, username(), password()); Statement s = c.createStatement()) { s.execute(sql); }
    }
}
