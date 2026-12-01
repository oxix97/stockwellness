package org.stockwellness.application.service.insight;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.stockwellness.adapter.out.persistence.stock.IndexAiAnalysisAdapter;
import org.stockwellness.adapter.out.persistence.stock.IndexDailyReadAdapter;
import org.stockwellness.application.port.out.external.SearchApiPort;
import org.stockwellness.application.port.out.sector.WeatherInsightPort;
import org.stockwellness.application.port.out.stock.IndexAiAnalysisPort;
import org.stockwellness.domain.stock.event.MarketScoreCalculatedEvent;
import org.stockwellness.support.ManualSqlTestSupport;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
class WeatherInsightServicePostgresTest {
    private static final LocalDate PREVIOUS_DATE = LocalDate.of(2026, 11, 17);
    private static final LocalDate TARGET_DATE = LocalDate.of(2026, 11, 18);

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    private static JdbcTemplate jdbc;
    private static ObjectMapper objectMapper;
    private static PlatformTransactionManager transactionManager;
    private static TransactionTemplate transaction;
    private static IndexDailyReadAdapter indexDailyReadAdapter;
    private static MarketWeatherSnapshotAssembler snapshotAssembler;
    private static IndexAiAnalysisAdapter indexAiAnalysisAdapter;
    private static MarketWeatherService marketWeatherService;

    private SearchApiPort searchApiPort;
    private WeatherInsightPort weatherInsightPort;
    private WeatherInsightService transactionalWeatherInsightService;

    private Long kospiSeriesId;
    private Long electronicsSeriesId;
    private Long financeSeriesId;
    private Long chemicalSeriesId;
    private Long constructionSeriesId;

    @BeforeAll
    static void initializeSchema() {
        var dataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        ManualSqlTestSupport.initializeRedesignedPostgres(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        objectMapper = new ObjectMapper().findAndRegisterModules();
        transactionManager = new DataSourceTransactionManager(dataSource);
        transaction = new TransactionTemplate(transactionManager);
        indexDailyReadAdapter = new IndexDailyReadAdapter(jdbc);
        snapshotAssembler = new MarketWeatherSnapshotAssembler(indexDailyReadAdapter, objectMapper);
        indexAiAnalysisAdapter = new IndexAiAnalysisAdapter(jdbc);
        marketWeatherService = new MarketWeatherService(
                indexDailyReadAdapter, indexAiAnalysisAdapter, snapshotAssembler, objectMapper);
    }

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM index_ai_analysis");
        jdbc.update("DELETE FROM index_weather");
        jdbc.update("DELETE FROM index_daily");
        jdbc.update("DELETE FROM index_series");
        jdbc.update("DELETE FROM market_index");

        kospiSeriesId = insertSeries("KOSPI:0001", "KOSPI", "MARKET", "0001", "0001");
        electronicsSeriesId = insertSeries("KOSPI:0002", "전기전자", "SECTOR", null, "0002");
        financeSeriesId = insertSeries("KOSPI:0003", "금융", "SECTOR", null, "0003");
        chemicalSeriesId = insertSeries("KOSPI:0004", "화학", "SECTOR", null, "0004");
        constructionSeriesId = insertSeries("KOSPI:0005", "건설", "SECTOR", null, "0005");

        insertFinalWeather(kospiSeriesId, PREVIOUS_DATE, "65", 1);
        insertFinalWeather(electronicsSeriesId, PREVIOUS_DATE, "70", 1);
        insertFinalWeather(financeSeriesId, PREVIOUS_DATE, "60", 1);
        insertFinalWeather(chemicalSeriesId, PREVIOUS_DATE, "50", 1);
        insertFinalWeather(constructionSeriesId, PREVIOUS_DATE, "40", 1);

        var prevSnapshot = snapshotAssembler.loadCompleteSnapshot("KOSPI", PREVIOUS_DATE).orElseThrow();
        indexAiAnalysisAdapter.save(new IndexAiAnalysisPort.IndexAiAnalysisRecord(
                kospiSeriesId, PREVIOUS_DATE, IndexAiAnalysisPort.ANALYSIS_KIND_MARKET_WEATHER,
                "gpt-4o-mini", "market-weather-v1", prevSnapshot.marketInputManifest(),
                "{\"summary\":\"이전 정상 시장 해설\"}", "SUCCEEDED", Instant.parse("2026-11-17T08:00:00Z")));
        indexAiAnalysisAdapter.save(new IndexAiAnalysisPort.IndexAiAnalysisRecord(
                electronicsSeriesId, PREVIOUS_DATE, IndexAiAnalysisPort.ANALYSIS_KIND_SECTOR_WEATHER,
                "gpt-4o-mini", "sector-weather-v1", prevSnapshot.sectors().getFirst().inputManifest(),
                "{\"title\":\"이전 정상 제목\",\"insight\":\"이전 정상 섹터 해설\"}",
                "SUCCEEDED", Instant.parse("2026-11-17T08:00:00Z")));

        insertFinalWeather(kospiSeriesId, TARGET_DATE, "75", 1);
        insertFinalWeather(electronicsSeriesId, TARGET_DATE, "90", 1);
        insertFinalWeather(financeSeriesId, TARGET_DATE, "80", 1);
        insertFinalWeather(chemicalSeriesId, TARGET_DATE, "70", 1);
        insertFinalWeather(constructionSeriesId, TARGET_DATE, "30", 1);

        searchApiPort = mock(SearchApiPort.class);
        weatherInsightPort = mock(WeatherInsightPort.class);
        transactionalWeatherInsightService = new WeatherInsightService(
                searchApiPort, weatherInsightPort, indexAiAnalysisAdapter, objectMapper,
                snapshotAssembler, transactionManager);
    }

    @Test
    void sector_ai_failure_rolls_back_current_date_and_preserves_previous_eod() {
        MarketScoreCalculatedEvent event = snapshotAssembler.loadCompleteSnapshot("KOSPI", TARGET_DATE)
                .orElseThrow().toEvent();
        when(searchApiPort.searchFinancialNews(anyString())).thenReturn("");
        when(weatherInsightPort.generateMarketWeatherSummary(68, "KOSPI", ""))
                .thenReturn("당일 시장 해설");
        when(weatherInsightPort.generateSectorWeatherInsight("전기전자", 90, ""))
                .thenReturn(new WeatherInsightPort.SectorWeatherInsight("당일 제목", "당일 해설"));
        when(weatherInsightPort.generateSectorWeatherInsight("금융", 80, ""))
                .thenThrow(new IllegalStateException("provider unavailable"));

        assertThatThrownBy(() -> transactionalWeatherInsightService.generateInsights(event))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("provider unavailable");

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM index_ai_analysis WHERE trade_date = ?", Integer.class, TARGET_DATE))
                .isZero();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM index_ai_analysis WHERE trade_date = ?", Integer.class, PREVIOUS_DATE))
                .isEqualTo(2);
    }

    @Test
    void allows_empty_tavily_news_persists_top_three_sectors_and_excludes_stale_ai_after_revision() {
        // Before AI arrives, quantitative score is available and AI fields are null.
        var beforeAi = marketWeatherService.getLatestMarketWeather("KOSPI").orElseThrow();
        assertThat(beforeAi.baseDate()).isEqualTo(TARGET_DATE);
        assertThat(beforeAi.weatherScore()).isEqualTo(68);
        assertThat(beforeAi.aiSummary()).isNull();
        assertThat(beforeAi.topSectors()).extracting("sectorCode").containsExactly("0002", "0003", "0004");
        assertThat(beforeAi.topSectors()).allSatisfy(sector -> {
            assertThat(sector.aiTitle()).isNull();
            assertThat(sector.aiInsight()).isNull();
        });

        MarketScoreCalculatedEvent event = snapshotAssembler.loadCompleteSnapshot("KOSPI", TARGET_DATE)
                .orElseThrow().toEvent();
        when(searchApiPort.searchFinancialNews(anyString())).thenReturn("");
        when(weatherInsightPort.generateMarketWeatherSummary(68, "KOSPI", ""))
                .thenReturn("강세장 흐름 요약");
        when(weatherInsightPort.generateSectorWeatherInsight(anyString(), anyInt(), anyString()))
                .thenAnswer(invocation -> {
                    String sectorName = invocation.getArgument(0);
                    return new WeatherInsightPort.SectorWeatherInsight(
                            sectorName + " 주도", sectorName + " 상세 인사이트");
                });

        // Reprocess same input twice -> second run skips redundant AI calls and keeps 1 row per key
        transactionalWeatherInsightService.generateInsights(event);
        transactionalWeatherInsightService.generateInsights(event);

        verify(weatherInsightPort, times(1)).generateMarketWeatherSummary(68, "KOSPI", "");
        verify(weatherInsightPort, times(3)).generateSectorWeatherInsight(anyString(), anyInt(), anyString());
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM index_ai_analysis WHERE trade_date = ? AND status = 'SUCCEEDED'",
                Integer.class, TARGET_DATE)).isEqualTo(4);

        var withAi = marketWeatherService.getLatestMarketWeather("KOSPI").orElseThrow();
        assertThat(withAi.aiSummary()).isEqualTo("강세장 흐름 요약");
        assertThat(withAi.topSectors()).extracting("sectorCode").containsExactly("0002", "0003", "0004");
        assertThat(withAi.topSectors()).extracting("aiTitle")
                .containsExactly("전기전자 주도", "금융 주도", "화학 주도");
        assertThat(withAi.bottomSectors()).allSatisfy(sector -> {
            assertThat(sector.aiTitle()).isNull();
            assertThat(sector.aiInsight()).isNull();
        });

        // Revision bumps electronics index_daily revision 1 -> 2 and recalculates index_weather
        jdbc.update("UPDATE index_daily SET revision = 2 WHERE series_id = ? AND trade_date = ?",
                electronicsSeriesId, TARGET_DATE);
        String revisedManifest = """
                {"source":"index_daily","seriesId":%d,"targetDate":"%s",
                 "observations":[{"date":"%s","revision":2}]}
                """.formatted(electronicsSeriesId, TARGET_DATE, TARGET_DATE);
        jdbc.update("UPDATE index_weather SET score = 45, input_manifest = ?::jsonb WHERE series_id = ? AND trade_date = ?",
                revisedManifest, electronicsSeriesId, TARGET_DATE);

        var afterRevision = marketWeatherService.getLatestMarketWeather("KOSPI").orElseThrow();
        assertThat(afterRevision.weatherScore()).isEqualTo(56);
        assertThat(afterRevision.aiSummary()).isNull();
        assertThat(afterRevision.topSectors()).extracting("sectorCode").containsExactly("0003", "0004", "0002");
        assertThat(afterRevision.topSectors().get(0).aiTitle()).isEqualTo("금융 주도");
        assertThat(afterRevision.topSectors().get(1).aiTitle()).isEqualTo("화학 주도");
        assertThat(afterRevision.topSectors().get(2).aiTitle()).isNull();
        assertThat(afterRevision.topSectors().get(2).aiInsight()).isNull();
    }

    @Test
    void concurrent_saves_for_same_input_do_not_create_duplicate_succeeded_rows() throws Exception {
        var snapshot = snapshotAssembler.loadCompleteSnapshot("KOSPI", TARGET_DATE).orElseThrow();
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Callable<Void> saveTask = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                transaction.executeWithoutResult(status -> indexAiAnalysisAdapter.save(
                        new IndexAiAnalysisPort.IndexAiAnalysisRecord(
                                kospiSeriesId,
                                TARGET_DATE,
                                IndexAiAnalysisPort.ANALYSIS_KIND_MARKET_WEATHER,
                                "gpt-4o-mini",
                                "market-weather-v1",
                                snapshot.marketInputManifest(),
                                "{\"summary\":\"동시 저장 테스트\"}",
                                "SUCCEEDED",
                                Instant.now()
                        )));
                return null;
            };
            Future<Void> first = executor.submit(saveTask);
            Future<Void> second = executor.submit(saveTask);
            ready.await(5, TimeUnit.SECONDS);
            start.countDown();
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }

        Integer count = jdbc.queryForObject("""
                SELECT count(*) FROM index_ai_analysis
                WHERE series_id = ? AND trade_date = ? AND analysis_kind = 'MARKET_WEATHER' AND status = 'SUCCEEDED'
                """, Integer.class, kospiSeriesId, TARGET_DATE);
        assertThat(count).isEqualTo(1);
    }

    @Test
    void external_ai_calls_run_outside_db_transaction_and_stale_events_are_skipped() {
        MarketScoreCalculatedEvent event = snapshotAssembler.loadCompleteSnapshot("KOSPI", TARGET_DATE)
                .orElseThrow().toEvent();
        AtomicBoolean txActiveDuringAi = new AtomicBoolean(true);
        when(searchApiPort.searchFinancialNews(anyString())).thenAnswer(invocation -> {
            txActiveDuringAi.set(TransactionSynchronizationManager.isActualTransactionActive());
            return "";
        });
        when(weatherInsightPort.generateMarketWeatherSummary(68, "KOSPI", "")).thenAnswer(invocation -> {
            txActiveDuringAi.set(TransactionSynchronizationManager.isActualTransactionActive());
            return "요약";
        });
        when(weatherInsightPort.generateSectorWeatherInsight(anyString(), anyInt(), anyString())).thenAnswer(invocation -> {
            txActiveDuringAi.set(TransactionSynchronizationManager.isActualTransactionActive());
            return new WeatherInsightPort.SectorWeatherInsight("제목", "해설");
        });

        transactionalWeatherInsightService.generateInsights(event);
        assertThat(txActiveDuringAi.get()).isFalse();

        // Now revise electronics -> old event becomes stale and must skip external AI calls completely
        jdbc.update("UPDATE index_daily SET revision = 2 WHERE series_id = ? AND trade_date = ?",
                electronicsSeriesId, TARGET_DATE);
        String revisedManifest = """
                {"source":"index_daily","seriesId":%d,"targetDate":"%s",
                 "observations":[{"date":"%s","revision":2}]}
                """.formatted(electronicsSeriesId, TARGET_DATE, TARGET_DATE);
        jdbc.update("UPDATE index_weather SET score = 45, input_manifest = ?::jsonb WHERE series_id = ? AND trade_date = ?",
                revisedManifest, electronicsSeriesId, TARGET_DATE);

        SearchApiPort staleSearch = mock(SearchApiPort.class);
        WeatherInsightPort staleAi = mock(WeatherInsightPort.class);
        WeatherInsightService staleCheckService = new WeatherInsightService(
                staleSearch, staleAi, indexAiAnalysisAdapter, objectMapper, snapshotAssembler, transactionManager);

        staleCheckService.generateInsights(event);

        verifyNoInteractions(staleSearch, staleAi);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM index_ai_analysis WHERE trade_date = ? AND input_manifest = ?::jsonb",
                Integer.class, TARGET_DATE, event.inputManifest())).isEqualTo(1);
    }

    private Long insertSeries(String indexKey, String name, String kind, String publicCode, String code) {
        Long indexId = jdbc.queryForObject("""
                INSERT INTO market_index(index_key, name, kind, public_benchmark_code)
                VALUES (?, ?, ?, ?) RETURNING id
                """, Long.class, indexKey, name, kind, publicCode);
        return jdbc.queryForObject("""
                INSERT INTO index_series(index_id, provider, provider_namespace, provider_series_code,
                    calendar_market_code, return_basis, dividend_basis, currency, is_canonical)
                VALUES (?, 'KIS', 'kis.idxcode.KOSPI', ?, 'KOSPI', 'PRICE', 'NONE', 'KRW', true) RETURNING id
                """, Long.class, indexId, code);
    }

    private void insertFinalWeather(Long seriesId, LocalDate date, String score, int revision) {
        jdbc.update("""
                INSERT INTO index_daily(series_id, trade_date, close_value, price_status, price_source, collected_at, revision)
                VALUES (?, ?, 100, 'FINAL', 'KIS:test', now(), ?)
                """, seriesId, date, revision);
        String manifest = """
                {"source":"index_daily","seriesId":%d,"targetDate":"%s",
                 "observations":[{"date":"%s","revision":%d}]}
                """.formatted(seriesId, date, date, revision);
        jdbc.update("""
                INSERT INTO index_weather(series_id, trade_date, score, status, score_version, input_manifest, calculated_at)
                VALUES (?, ?, ?, 'FINAL', 'market-weather-v1', ?::jsonb, now())
                """, seriesId, date, new BigDecimal(score), manifest);
    }
}
