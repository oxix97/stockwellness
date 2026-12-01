package org.stockwellness.adapter.out.persistence.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.stockwellness.config.JpaConfig;
import org.stockwellness.config.KafkaTopicConfig;
import org.stockwellness.domain.outbox.OutboxEvent;
import org.stockwellness.support.ManualSqlTestSupport;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
@DirtiesContext
@SpringBootTest(
        classes = OutboxAdapterPoolConcurrencyPostgresTest.TestApp.class,
        properties = {
                "spring.datasource.hikari.maximum-pool-size=2",
                "spring.datasource.hikari.minimum-idle=2",
                "spring.datasource.hikari.connection-timeout=10000",
                "spring.jpa.hibernate.ddl-auto=validate",
                "spring.sql.init.mode=never",
                "spring.docker.compose.enabled=false",
                "spring.ai.openai.api-key=dummy-openai-key"
        }
)
class OutboxAdapterPoolConcurrencyPostgresTest {

    private static PostgreSQLContainer<?> postgres;

    @Autowired private OutboxAdapter outboxAdapter;
    @Autowired private TransactionTemplate transactionTemplate;
    @Autowired private JdbcTemplate jdbcTemplate;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        postgres = new PostgreSQLContainer<>("postgres:15-alpine");
        postgres.start();
        ManualSqlTestSupport.initializeRedesignedPostgres(
                new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.datasource.driver-class-name", postgres::getDriverClassName);
    }

    @AfterAll
    static void tearDown() {
        if (postgres != null) {
            postgres.stop();
        }
    }

    @BeforeEach
    void clearOutbox() {
        jdbcTemplate.update("DELETE FROM outbox_event");
    }

    @Test
    void concurrent_saveIfAbsent_reuses_transaction_connection_without_pool_deadlock_or_duplicates() throws Exception {
        String payload = "{\"eventKey\":\"KOSPI:2026-11-18\",\"overallScore\":70}";
        String lockKey = KafkaTopicConfig.MARKET_SCORE_CALCULATED_TOPIC + "|KOSPI:2026-11-18";

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Boolean> task = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return Boolean.TRUE.equals(transactionTemplate.execute(status ->
                        outboxAdapter.saveIfAbsent(
                                OutboxEvent.create(KafkaTopicConfig.MARKET_SCORE_CALCULATED_TOPIC, payload),
                                lockKey)));
            };
            Future<Boolean> first = pool.submit(task);
            Future<Boolean> second = pool.submit(task);
            ready.await(5, TimeUnit.SECONDS);
            start.countDown();
            boolean r1 = first.get(5, TimeUnit.SECONDS);
            boolean r2 = second.get(5, TimeUnit.SECONDS);
            assertThat(r1 ^ r2).isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_event", Integer.class)).isEqualTo(1);
    }

    @SpringBootConfiguration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {KafkaAutoConfiguration.class, RedisAutoConfiguration.class})
    @EntityScan(basePackages = "org.stockwellness.domain.outbox")
    @EnableJpaRepositories(basePackages = "org.stockwellness.adapter.out.persistence.outbox")
    @Import({JpaConfig.class, OutboxAdapter.class})
    static class TestApp {}
}
