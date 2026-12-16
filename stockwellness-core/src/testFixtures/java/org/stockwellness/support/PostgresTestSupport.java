package org.stockwellness.support;

import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

public final class PostgresTestSupport {
    private static final String URL = "TEST_POSTGRES_URL";
    private static final String USERNAME = "TEST_POSTGRES_USERNAME";
    private static final String PASSWORD = "TEST_POSTGRES_PASSWORD";

    private PostgresTestSupport() {}

    public static Database connect(PostgreSQLContainer<?> container) {
        String url = System.getenv(URL);
        if (url != null && !url.isBlank()) {
            if (!url.matches("jdbc:postgresql://(localhost|127\\.0\\.0\\.1):[0-9]+/[A-Za-z0-9_-]*_test(?:\\?.*)?")) {
                throw new IllegalStateException(URL + " must target a local disposable database ending in _test");
            }
            return new Database(url, required(USERNAME), required(PASSWORD));
        }

        container.start();
        return new Database(container.getJdbcUrl(), container.getUsername(), container.getPassword());
    }

    public static void stop(PostgreSQLContainer<?> container) {
        if (container.isRunning()) container.stop();
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException(name + " is required with " + URL);
        return value;
    }

    public record Database(String url, String username, String password) {}

    public static final class PostgresAvailable implements ExecutionCondition {
        @Override
        public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
            if (System.getenv(URL) != null && !System.getenv(URL).isBlank()) {
                return ConditionEvaluationResult.enabled("external disposable PostgreSQL configured");
            }
            try {
                return DockerClientFactory.instance().isDockerAvailable()
                        ? ConditionEvaluationResult.enabled("Docker is available")
                        : ConditionEvaluationResult.disabled("PostgreSQL unavailable: configure a local disposable TEST_POSTGRES_URL");
            } catch (RuntimeException exception) {
                return ConditionEvaluationResult.disabled("PostgreSQL unavailable: configure a local disposable TEST_POSTGRES_URL");
            }
        }
    }
}
