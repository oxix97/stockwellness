package org.stockwellness.adapter.in.web.insight;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import org.stockwellness.StockwellnessApiApplication;
import org.stockwellness.adapter.out.external.ai.OpenAiAdapter;
import org.stockwellness.application.port.in.batch.MarketWeatherEventPublishUseCase;
import org.stockwellness.application.port.out.auth.RefreshTokenPort;
import org.stockwellness.application.port.out.external.SearchApiPort;
import org.stockwellness.application.port.out.outbox.OutboxPort;
import org.stockwellness.application.port.out.sector.WeatherInsightPort;
import org.stockwellness.application.service.marketdata.MarketDataRevisionService;
import org.stockwellness.config.KafkaTopicConfig;
import org.stockwellness.domain.outbox.OutboxEvent;
import org.stockwellness.domain.stock.event.MarketDataRevisionEvent;
import org.stockwellness.domain.stock.event.MarketScoreCalculatedEvent;
import org.stockwellness.support.ManualSqlTestSupport;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

@ExtendWith(MarketWeatherFullChainPostgresKafkaTest.DockerAvailable.class)
@SpringBootTest(
        classes = StockwellnessApiApplication.class,
        properties = {
                "spring.jpa.hibernate.ddl-auto=validate",
                "spring.sql.init.mode=never",
                "spring.docker.compose.enabled=false",
                "spring.kafka.admin.auto-create=false",
                "spring.kafka.listener.auto-startup=false",
                "spring.kafka.consumer.auto-offset-reset=earliest",
                "spring.cache.type=none",
                "management.health.redis.enabled=false",
                "management.health.kafka.enabled=false",
                "KAKAO_CLIENT_ID=dummy-kakao-client-id",
                "KAKAO_CLIENT_SECRET=dummy-kakao-client-secret",
                "GOOGLE_CLIENT_ID=dummy-google-client-id",
                "GOOGLE_CLIENT_SECRET=dummy-google-client-secret",
                "OPENAI_API_KEY=dummy-openai-key",
                "JWT_SECRET=dGhpcy1pcy10ZXN0LXNlY3JldC1rZXktZm9yLXN0b2Nrd2VsbG5lc3MtcHJvamVjdC13aGljaC1pcy1zYWZl",
                "KIS_APP_KEY=dummy-kis-key",
                "KIS_APP_SECRET=dummy-kis-secret",
                "REDIRECT_URL=http://localhost:5173/auth/callback",
                "SLACK_WEBHOOK_URL_API="
        }
)
@AutoConfigureMockMvc
@DirtiesContext
@EmbeddedKafka(
        partitions = 1,
        topics = {
                KafkaTopicConfig.MARKET_SCORE_CALCULATED_TOPIC,
                KafkaTopicConfig.MARKET_SCORE_CALCULATED_DLT_TOPIC,
                KafkaTopicConfig.MARKET_DATA_REVISION_COMPLETED_TOPIC
        },
        bootstrapServersProperty = "spring.kafka.bootstrap-servers"
)
@ActiveProfiles("prod")
class MarketWeatherFullChainPostgresKafkaTest {
    private static final LocalDate TRADE_DATE = LocalDate.of(2026, 11, 18);
    private static final Duration WAIT = Duration.ofSeconds(30);

    private static PostgreSQLContainer<?> postgres;

    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private MockMvc mockMvc;
    @Autowired private MarketWeatherEventPublishUseCase publishUseCase;
    @Autowired private OutboxPort outboxPort;
    @Autowired private TransactionTemplate transactionTemplate;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private KafkaTemplate<String, Object> kafkaTemplate;
    @Autowired private MarketDataRevisionService revisionService;
    @Autowired private KafkaListenerEndpointRegistry listenerRegistry;
    @Autowired private EmbeddedKafkaBroker embeddedKafkaBroker;

    @MockitoBean private LettuceConnectionFactory redisConnectionFactory;
    @MockitoBean private RefreshTokenPort refreshTokenPort;
    @MockitoBean private CacheManager cacheManager;
    @MockitoBean private SearchApiPort searchApiPort;
    @MockitoBean private OpenAiAdapter openAiAdapter;

    private Long electronicsSeriesId;
    private MessageListenerContainer weatherListener;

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
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
    }

    @AfterAll
    static void stopPostgres() {
        if (postgres != null) {
            postgres.stop();
        }
    }

    @AfterEach
    void stopWeatherListener() {
        if (weatherListener != null) {
            weatherListener.stop();
        }
    }

    @BeforeEach
    void setUp() {
        jdbcTemplate.update("DELETE FROM outbox_event");
        jdbcTemplate.update("DELETE FROM index_ai_analysis");
        jdbcTemplate.update("DELETE FROM index_weather");
        jdbcTemplate.update("DELETE FROM index_technical_indicator");
        jdbcTemplate.update("DELETE FROM index_daily");
        jdbcTemplate.update("DELETE FROM index_series");
        jdbcTemplate.update("DELETE FROM market_index");

        Long marketSeriesId = insertSeries("KOSPI:0001", "KOSPI", "MARKET", "0001", "0001");
        electronicsSeriesId = insertSeries("KOSPI:0002", "전기전자", "SECTOR", null, "0002");
        Long financeSeriesId = insertSeries("KOSPI:0003", "금융", "SECTOR", null, "0003");
        Long chemicalSeriesId = insertSeries("KOSPI:0004", "화학", "SECTOR", null, "0004");
        Long constructionSeriesId = insertSeries("KOSPI:0005", "건설", "SECTOR", null, "0005");

        insertFinalWeatherHistory(marketSeriesId, "75");
        insertFinalWeatherHistory(electronicsSeriesId, "90");
        insertFinalWeatherHistory(financeSeriesId, "80");
        insertFinalWeatherHistory(chemicalSeriesId, "70");
        insertFinalWeatherHistory(constructionSeriesId, "30");

        Long kosdaqMarketId = insertSeries("KOSDAQ:1001", "KOSDAQ", "MARKET", "1001", "1001", "kis.idxcode.KOSDAQ", "KOSDAQ");
        Long kosdaqSectorId = insertSeries("KOSDAQ:1002", "바이오", "SECTOR", null, "1002", "kis.idxcode.KOSDAQ", "KOSDAQ");
        insertFinalWeatherHistory(kosdaqMarketId, "60");
        insertFinalWeatherHistory(kosdaqSectorId, "60");
    }

    @Test
    void outbox_deduplication_kafka_consumer_and_revision_republish_work_end_to_end() throws Exception {
        weatherListener = listenerRegistry.getListenerContainers().stream()
                .filter(container -> {
                    String[] topics = container.getContainerProperties().getTopics();
                    return topics != null && List.of(topics).contains(KafkaTopicConfig.MARKET_SCORE_CALCULATED_TOPIC);
                })
                .findFirst()
                .orElseThrow();
        weatherListener.start();
        Awaitility.await().atMost(WAIT).until(() ->
                weatherListener.getAssignedPartitions().size() == embeddedKafkaBroker.getPartitionsPerTopic());

        given(searchApiPort.searchFinancialNews(anyString())).willReturn("");
        given(openAiAdapter.generateMarketWeatherSummary(anyInt(), anyString(), anyString())).willReturn("초기 시장 요약");
        given(openAiAdapter.generateSectorWeatherInsight(anyString(), anyInt(), anyString()))
                .willAnswer(invocation -> new WeatherInsightPort.SectorWeatherInsight(
                        invocation.getArgument(0) + " 초기", invocation.getArgument(0) + " 초기 분석"));

        // 1. Concurrent outbox publish on real PostgreSQL creates 2 outbox_event rows (KOSPI + KOSDAQ)
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Integer> task = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return publishUseCase.publishIfCompleteAndCurrent(TRADE_DATE);
            };
            Future<Integer> f1 = pool.submit(task);
            Future<Integer> f2 = pool.submit(task);
            ready.await(5, TimeUnit.SECONDS);
            start.countDown();
            assertThat(f1.get(10, TimeUnit.SECONDS) + f2.get(10, TimeUnit.SECONDS)).isEqualTo(2);
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM outbox_event WHERE topic = ?",
                Integer.class, KafkaTopicConfig.MARKET_SCORE_CALCULATED_TOPIC)).isEqualTo(2);

        // 2. Relay pending outbox (FOR UPDATE SKIP LOCKED) -> Kafka -> WeatherEventConsumer -> index_ai_analysis -> API
        relayPendingMarketScoreOutbox();

        Awaitility.await().atMost(WAIT).untilAsserted(() -> {
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM index_ai_analysis WHERE trade_date = ? AND status = 'SUCCEEDED'",
                    Integer.class, TRADE_DATE)).isEqualTo(7);
        });
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM outbox_event WHERE topic = ? AND status = 'COMPLETED'",
                Integer.class, KafkaTopicConfig.MARKET_SCORE_CALCULATED_TOPIC)).isEqualTo(2);

        mockMvc.perform(get("/api/v1/market-weather/latest").param("marketType", "KOSPI"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.weatherScore").value(68))
                .andExpect(jsonPath("$.data.aiSummary").value("초기 시장 요약"))
                .andExpect(jsonPath("$.data.topSectors[0].sectorCode").value("0002"))
                .andExpect(jsonPath("$.data.topSectors[0].aiTitle").value("전기전자 초기"));

        // 3. Revision on KOSPI electronics triggers re-publish ONLY for KOSPI (not KOSDAQ)
        jdbcTemplate.update("""
                UPDATE index_daily
                SET revision = 2, advance_count = 1, decline_count = 900, upper_limit_count = 0, lower_limit_count = 20
                WHERE series_id = ? AND trade_date = ?
                """, electronicsSeriesId, TRADE_DATE);

        given(openAiAdapter.generateMarketWeatherSummary(anyInt(), anyString(), anyString())).willReturn("정정 코스피 요약");
        given(openAiAdapter.generateSectorWeatherInsight(anyString(), anyInt(), anyString()))
                .willAnswer(invocation -> new WeatherInsightPort.SectorWeatherInsight(
                        invocation.getArgument(0) + " 정정", invocation.getArgument(0) + " 정정 분석"));

        revisionService.recalculate(MarketDataRevisionEvent.index(electronicsSeriesId, TRADE_DATE, 2));

        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM outbox_event WHERE topic = ?",
                Integer.class, KafkaTopicConfig.MARKET_SCORE_CALCULATED_TOPIC)).isEqualTo(3);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM outbox_event WHERE topic = ? AND status = 'PENDING' AND payload LIKE '%\"marketType\":\"KOSPI\"%'",
                Integer.class, KafkaTopicConfig.MARKET_SCORE_CALCULATED_TOPIC)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM outbox_event WHERE topic = ? AND status = 'PENDING' AND payload LIKE '%\"marketType\":\"KOSDAQ\"%'",
                Integer.class, KafkaTopicConfig.MARKET_SCORE_CALCULATED_TOPIC)).isZero();

        relayPendingMarketScoreOutbox();

        Awaitility.await().atMost(WAIT).untilAsserted(() ->
                mockMvc.perform(get("/api/v1/market-weather/latest").param("marketType", "KOSPI"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.aiSummary").value("정정 코스피 요약")));
    }

    private void relayPendingMarketScoreOutbox() {
        transactionTemplate.executeWithoutResult(status -> {
            for (OutboxEvent event : outboxPort.findPendingEvents()) {
                if (KafkaTopicConfig.MARKET_SCORE_CALCULATED_TOPIC.equals(event.getTopic())) {
                    try {
                        MarketScoreCalculatedEvent payload = objectMapper.readValue(
                                event.getPayload(), MarketScoreCalculatedEvent.class);
                        kafkaTemplate.send(event.getTopic(), payload.eventKey(), payload)
                                .get(10, TimeUnit.SECONDS);
                    } catch (Exception ex) {
                        throw new IllegalStateException(ex);
                    }
                }
                event.complete();
            }
        });
    }

    private Long insertSeries(String indexKey, String name, String kind, String publicCode, String code) {
        return insertSeries(indexKey, name, kind, publicCode, code, "kis.idxcode.KOSPI", "KOSPI");
    }

    private Long insertSeries(
            String indexKey,
            String name,
            String kind,
            String publicCode,
            String code,
            String namespace,
            String marketCode
    ) {
        Long indexId = jdbcTemplate.queryForObject("""
                INSERT INTO market_index(index_key, name, kind, public_benchmark_code)
                VALUES (?, ?, ?, ?) RETURNING id
                """, Long.class, indexKey, name, kind, publicCode);
        return jdbcTemplate.queryForObject("""
                INSERT INTO index_series(index_id, provider, provider_namespace, provider_series_code,
                    calendar_market_code, return_basis, dividend_basis, currency, is_canonical)
                VALUES (?, 'KIS', ?, ?, ?, 'PRICE', 'NONE', 'KRW', true) RETURNING id
                """, Long.class, indexId, namespace, code, marketCode);
    }

    private void insertFinalWeatherHistory(Long seriesId, String targetScore) {
        List<LocalDate> dates = new ArrayList<>();
        for (LocalDate d = TRADE_DATE; dates.size() < 24; d = d.minusDays(1)) {
            if (d.getDayOfWeek().getValue() < 6) {
                dates.add(d);
            }
        }
        java.util.Collections.reverse(dates);
        for (int i = 0; i < dates.size(); i++) {
            LocalDate date = dates.get(i);
            BigDecimal close = BigDecimal.valueOf(100 + i);
            jdbcTemplate.update("""
                    INSERT INTO index_daily(series_id, trade_date, open_value, high_value, low_value, close_value,
                        advance_count, decline_count, unchanged_count, upper_limit_count, lower_limit_count,
                        price_status, price_source, collected_at, revision)
                    VALUES (?, ?, ?, ?, ?, ?, 800, 100, 50, 5, 0, 'FINAL', 'KIS:test', now(), 1)
                    """, seriesId, date, close, close.add(BigDecimal.ONE), close.subtract(BigDecimal.ONE), close);
        }
        String manifest = """
                {"source":"index_daily","seriesId":%d,"targetDate":"%s",
                 "observations":[{"date":"%s","revision":1}]}
                """.formatted(seriesId, TRADE_DATE, TRADE_DATE);
        jdbcTemplate.update("""
                INSERT INTO index_weather(series_id, trade_date, score, status, score_version, input_manifest, calculated_at)
                VALUES (?, ?, ?, 'FINAL', 'market-weather-v1', ?::jsonb, now())
                """, seriesId, TRADE_DATE, new BigDecimal(targetScore), manifest);
    }

    static class DockerAvailable implements ExecutionCondition {
        @Override
        public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
            return DockerClientFactory.instance().isDockerAvailable()
                    ? ConditionEvaluationResult.enabled("PostgreSQL Testcontainers available")
                    : ConditionEvaluationResult.disabled(
                            "PostgreSQL unverified: Docker daemon unavailable; no H2 fallback");
        }
    }
}
