package com.example.subscription.testing;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

import org.testcontainers.postgresql.PostgreSQLContainer;

/** 테스트가 함께 쓰는 PostgreSQL. 운영처럼 스키마 소유자와 애플리케이션 계정을 나눈다. */
public final class TestPostgres {

    public static final String APP_USER = "receivables_app";
    public static final String APP_PASSWORD = "test-app";

    private static final PostgreSQLContainer CONTAINER = start();

    private TestPostgres() {
    }

    private static PostgreSQLContainer start() {
        var container = new PostgreSQLContainer("postgres:17-alpine").withCommand("postgres", "-c", "max_connections=300");
        container.start();
        try (var connection = DriverManager.getConnection(
                     container.getJdbcUrl(), container.getUsername(), container.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("CREATE ROLE " + APP_USER + " LOGIN PASSWORD '" + APP_PASSWORD + "'");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return container;
    }

    public static String url() {
        return CONTAINER.getJdbcUrl();
    }

    public static String ownerUser() {
        return CONTAINER.getUsername();
    }

    public static String ownerPassword() {
        return CONTAINER.getPassword();
    }

    public static Connection connectAsOwner() throws SQLException {
        return DriverManager.getConnection(url(), ownerUser(), ownerPassword());
    }

    public static Connection connectAsApp() throws SQLException {
        return DriverManager.getConnection(url(), APP_USER, APP_PASSWORD);
    }

    /** 모든 자료를 지우고 처음 상태로 돌린다. 애플리케이션 계정은 지울 수 없어 소유자로 한다. */
    public static void reset() throws SQLException {
        try (var connection = connectAsOwner(); var statement = connection.createStatement()) {
            statement.execute("""
                    DO $$ BEGIN
                        EXECUTE (SELECT 'TRUNCATE ' || string_agg(quote_ident(tablename), ', ')
                                 FROM pg_tables WHERE schemaname = 'public' AND tablename <> 'flyway_schema_history');
                    END $$;
                    INSERT INTO posting_gate VALUES (1, DATE '1999-12-31');
                    INSERT INTO external_request_gate VALUES (1, true, 0, 0, NULL, NULL);
                    """);
        }
    }
}
