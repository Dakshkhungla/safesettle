package dev.daksh.safesettle;

import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Where the tests point.
 *
 * Default: a Testcontainers Postgres 16, which is what the spec asks for and what runs in CI.
 * If LEDGER_TEST_DB_URL is set, that database is used instead, so the suite can run against a
 * real Postgres on a machine without Docker. Nothing is mocked either way.
 */
final class TestDatabase {

    private static final String url;
    private static final String username;
    private static final String password;
    private static final String kind;

    static {
        String provided = System.getenv("LEDGER_TEST_DB_URL");
        if (provided != null && !provided.isBlank()) {
            url = provided;
            username = orDefault(System.getenv("LEDGER_TEST_DB_USER"), "postgres");
            password = orDefault(System.getenv("LEDGER_TEST_DB_PASSWORD"), "");
            kind = "provided database " + url;
        } else {
            PostgreSQLContainer<?> container = new PostgreSQLContainer<>("postgres:16")
                    .withDatabaseName("transfer")
                    .withUsername("transfer")
                    .withPassword("transfer");
            container.start();
            url = container.getJdbcUrl();
            username = container.getUsername();
            password = container.getPassword();
            kind = "testcontainers postgres:16";
        }
    }

    private TestDatabase() {
    }

    static String url() {
        return url;
    }

    static String username() {
        return username;
    }

    static String password() {
        return password;
    }

    static String kind() {
        return kind;
    }

    private static String orDefault(String value, String fallback) {
        return value == null ? fallback : value;
    }
}
