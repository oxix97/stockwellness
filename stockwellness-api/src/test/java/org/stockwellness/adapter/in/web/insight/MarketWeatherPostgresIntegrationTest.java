package org.stockwellness.adapter.in.web.insight;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.time.LocalDate;

import org.junit.jupiter.api.AfterAll;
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
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.stockwellness.StockwellnessApiApplication;
import org.stockwellness.adapter.out.external.ai.OpenAiAdapter;
import org.stockwellness.application.port.out.auth.RefreshTokenPort;
import org.stockwellness.application.port.out.external.SearchApiPort;
import org.stockwellness.application.port.out.sector.WeatherInsightPort;
import org.stockwellness.application.service.insight.MarketWeatherSnapshotAssembler;
import org.stockwellness.application.service.insight.WeatherInsightService;
import org.stockwellness.support.ManualSqlTestSupport;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

@ExtendWith(MarketWeatherPostgresIntegrationTest.DockerAvailable.class)
@SpringBootTest(
        classes = StockwellnessApiApplication.class,
        properties = {
                "spring.jpa.hibernate.ddl-auto=validate",
                "spring.sql.init.mode=never",
                "spring.docker.compose.enabled=false",
                "spring.kafka.admin.auto-create=false",
                "spring.kafka.listener.auto-startup=false",
                "spring.kafka.bootstrap-servers=localhost:9092",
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
@ActiveProfiles("prod")
class MarketWeatherPostgresIntegrationTest {
    private static final LocalDate TRADE_DATE = LocalDate.of(2026, 11, 18);

    private static PostgreSQLContainer<?> postgres;

    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private MockMvc mockMvc;
    @Autowired private MarketWeatherSnapshotAssembler snapshotAssembler;
    @Autowired private WeatherInsightService weatherInsightService;

    @MockitoBean private LettuceConnectionFactory redisConnectionFactory;
    @MockitoBean private KafkaTemplate<String, Object> kafkaTemplate;
    @MockitoBean private KafkaAdmin kafkaAdmin;
    @MockitoBean private RefreshTokenPort refreshTokenPort;
    @MockitoBean private CacheManager cacheManager;
    @MockitoBean private SearchApiPort searchApiPort;
    @MockitoBean private OpenAiAdapter openAiAdapter;

    private Long electronicsSeriesId;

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

    @BeforeEach
    void setUp() {
        jdbcTemplate.update("DELETE FROM index_ai_analysis");
        jdbcTemplate.update("DELETE FROM index_weather");
        jdbcTemplate.update("DELETE FROM index_daily");
        jdbcTemplate.update("DELETE FROM index_series");
        jdbcTemplate.update("DELETE FROM market_index");

        Long marketSeriesId = insertSeries("KOSPI:0001", "KOSPI", "MARKET", "0001", "0001");
        electronicsSeriesId = insertSeries("KOSPI:0002", "전기전자", "SECTOR", null, "0002");
        Long financeSeriesId = insertSeries("KOSPI:0003", "금융", "SECTOR", null, "0003");
        Long chemicalSeriesId = insertSeries("KOSPI:0004", "화학", "SECTOR", null, "0004");
        Long constructionSeriesId = insertSeries("KOSPI:0005", "건설", "SECTOR", null, "0005");

        insertFinalWeather(marketSeriesId, "75", 1);
        insertFinalWeather(electronicsSeriesId, "90", 1);
        insertFinalWeather(financeSeriesId, "80", 1);
        insertFinalWeather(chemicalSeriesId, "70", 1);
        insertFinalWeather(constructionSeriesId, "30", 1);
    }

    @Test
    void api_serves_quantitative_before_ai_arrives_enriches_when_present_and_excludes_stale_ai_after_revision()
            throws Exception {
        // 1. AI not arrived yet -> quantitative fields served, AI fields null
        mockMvc.perform(get("/api/v1/market-weather/latest").param("marketType", "KOSPI"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.baseDate").value(TRADE_DATE.toString()))
                .andExpect(jsonPath("$.data.weatherScore").value(68))
                .andExpect(jsonPath("$.data.aiSummary").doesNotExist())
                .andExpect(jsonPath("$.data.topSectors[0].sectorCode").value("0002"))
                .andExpect(jsonPath("$.data.topSectors[0].aiTitle").doesNotExist());

        // 2. AI insight arrives via WeatherInsightService (with mock AI & empty Tavily)
        given(searchApiPort.searchFinancialNews(anyString())).willReturn("");
        given(openAiAdapter.generateMarketWeatherSummary(68, "KOSPI", "")).willReturn("코스피 상승 요약");
        given(openAiAdapter.generateSectorWeatherInsight(anyString(), anyInt(), anyString()))
                .willAnswer(invocation -> new WeatherInsightPort.SectorWeatherInsight(
                        invocation.getArgument(0) + " 강세", invocation.getArgument(0) + " 상승 흐름"));

        weatherInsightService.generateInsights(
                snapshotAssembler.loadCompleteSnapshot("KOSPI", TRADE_DATE).orElseThrow().toEvent());

        mockMvc.perform(get("/api/v1/market-weather/latest").param("marketType", "KOSPI"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.weatherScore").value(68))
                .andExpect(jsonPath("$.data.aiSummary").value("코스피 상승 요약"))
                .andExpect(jsonPath("$.data.topSectors[0].sectorCode").value("0002"))
                .andExpect(jsonPath("$.data.topSectors[0].aiTitle").value("전기전자 강세"))
                .andExpect(jsonPath("$.data.topSectors[0].aiInsight").value("전기전자 상승 흐름"))
                .andExpect(jsonPath("$.data.bottomSectors[0].aiTitle").doesNotExist());

        // 3. Revision changes electronics input -> market & revised sector AI become stale and are excluded
        jdbcTemplate.update("UPDATE index_daily SET revision = 2 WHERE series_id = ? AND trade_date = ?",
                electronicsSeriesId, TRADE_DATE);
        String revisedManifest = """
                {"source":"index_daily","seriesId":%d,"targetDate":"%s",
                 "observations":[{"date":"%s","revision":2}]}
                """.formatted(electronicsSeriesId, TRADE_DATE, TRADE_DATE);
        jdbcTemplate.update(
                "UPDATE index_weather SET score = 45, input_manifest = ?::jsonb WHERE series_id = ? AND trade_date = ?",
                revisedManifest, electronicsSeriesId, TRADE_DATE);

        mockMvc.perform(get("/api/v1/market-weather/latest").param("marketType", "KOSPI"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.weatherScore").value(56))
                .andExpect(jsonPath("$.data.aiSummary").doesNotExist())
                .andExpect(jsonPath("$.data.topSectors[0].sectorCode").value("0003"))
                .andExpect(jsonPath("$.data.topSectors[0].aiTitle").value("금융 강세"))
                .andExpect(jsonPath("$.data.topSectors[2].sectorCode").value("0002"))
                .andExpect(jsonPath("$.data.topSectors[2].aiTitle").doesNotExist())
                .andExpect(jsonPath("$.data.topSectors[2].aiInsight").doesNotExist());
    }

    private Long insertSeries(String indexKey, String name, String kind, String publicCode, String code) {
        Long indexId = jdbcTemplate.queryForObject("""
                INSERT INTO market_index(index_key, name, kind, public_benchmark_code)
                VALUES (?, ?, ?, ?) RETURNING id
                """, Long.class, indexKey, name, kind, publicCode);
        return jdbcTemplate.queryForObject("""
                INSERT INTO index_series(index_id, provider, provider_namespace, provider_series_code,
                    calendar_market_code, return_basis, dividend_basis, currency, is_canonical)
                VALUES (?, 'KIS', 'kis.idxcode.KOSPI', ?, 'KOSPI', 'PRICE', 'NONE', 'KRW', true) RETURNING id
                """, Long.class, indexId, code);
    }

    private void insertFinalWeather(Long seriesId, String score, int revision) {
        jdbcTemplate.update("""
                INSERT INTO index_daily(series_id, trade_date, close_value, price_status, price_source, collected_at, revision)
                VALUES (?, ?, 100, 'FINAL', 'KIS:test', now(), ?)
                """, seriesId, TRADE_DATE, revision);
        String manifest = """
                {"source":"index_daily","seriesId":%d,"targetDate":"%s",
                 "observations":[{"date":"%s","revision":%d}]}
                """.formatted(seriesId, TRADE_DATE, TRADE_DATE, revision);
        jdbcTemplate.update("""
                INSERT INTO index_weather(series_id, trade_date, score, status, score_version, input_manifest, calculated_at)
                VALUES (?, ?, ?, 'FINAL', 'market-weather-v1', ?::jsonb, now())
                """, seriesId, TRADE_DATE, new BigDecimal(score), manifest);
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
