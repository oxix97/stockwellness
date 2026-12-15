package org.stockwellness.application.service.insight;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.stockwellness.adapter.out.persistence.stock.IndexAiAnalysisAdapter;
import org.stockwellness.adapter.out.persistence.stock.IndexDailyReadAdapter;
import org.stockwellness.application.port.out.outbox.OutboxPort;
import org.stockwellness.config.KafkaTopicConfig;
import org.stockwellness.domain.outbox.OutboxEvent;
import org.stockwellness.domain.stock.event.MarketScoreCalculatedEvent;
import org.stockwellness.support.ManualSqlTestSupport;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
class MarketWeatherOutboxPostgresTest {
    private static final LocalDate PREVIOUS_DATE = LocalDate.of(2026, 11, 17);
    private static final LocalDate TARGET_DATE = LocalDate.of(2026, 11, 18);

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    private static JdbcTemplate jdbc;
    private static ObjectMapper objectMapper;
    private static IndexDailyReadAdapter indexDailyReadAdapter;
    private static MarketWeatherSnapshotAssembler snapshotAssembler;
    private static MarketWeatherService marketWeatherService;
    private static TransactionTemplate transaction;

    private List<OutboxEvent> savedOutboxEvents;
    private MarketWeatherOutboxService outboxService;

    @BeforeAll
    static void initializeSchema() {
        var dataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        ManualSqlTestSupport.initializeRedesignedPostgres(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        objectMapper = new ObjectMapper().findAndRegisterModules();
        indexDailyReadAdapter = new IndexDailyReadAdapter(jdbc);
        snapshotAssembler = new MarketWeatherSnapshotAssembler(indexDailyReadAdapter, objectMapper);
        marketWeatherService = new MarketWeatherService(
                indexDailyReadAdapter, new IndexAiAnalysisAdapter(jdbc), snapshotAssembler, objectMapper);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM index_ai_analysis");
        jdbc.update("DELETE FROM index_weather");
        jdbc.update("DELETE FROM index_daily");
        jdbc.update("DELETE FROM index_series");
        jdbc.update("DELETE FROM market_index");
        savedOutboxEvents = new ArrayList<>();
        OutboxPort inMemoryOutbox = new OutboxPort() {
            @Override
            public void save(OutboxEvent event) {
                savedOutboxEvents.add(event);
            }

            @Override
            public List<OutboxEvent> findPendingEvents() {
                return List.copyOf(savedOutboxEvents);
            }

            @Override
            public void update(OutboxEvent event) {
            }
        };
        outboxService = new MarketWeatherOutboxService(snapshotAssembler, inMemoryOutbox, objectMapper);
    }

    @Test
    void publishes_complete_and_current_kr_snapshots_matching_market_weather_service_score() throws Exception {
        Long kospiMarket = insertSeries("KOSPI:0001", "KOSPI", "MARKET", "0001", "kis.idxcode.KOSPI", "KOSPI", "KRW");
        Long kospiElectronics = insertSeries("KOSPI:0002", "전기전자", "SECTOR", null, "kis.idxcode.KOSPI", "0002", "KOSPI", "KRW");
        Long kospiFinance = insertSeries("KOSPI:0003", "금융", "SECTOR", null, "kis.idxcode.KOSPI", "0003", "KOSPI", "KRW");
        insertFinalWeather(kospiMarket, TARGET_DATE, "75", 1);
        insertFinalWeather(kospiElectronics, TARGET_DATE, "91", 1);
        insertFinalWeather(kospiFinance, TARGET_DATE, "30", 1);

        Long kosdaqMarket = insertSeries("KOSDAQ:1001", "KOSDAQ", "MARKET", "1001", "kis.idxcode.KOSDAQ", "KOSDAQ", "KRW");
        Long kosdaqBio = insertSeries("KOSDAQ:1002", "바이오", "SECTOR", null, "kis.idxcode.KOSDAQ", "1002", "KOSDAQ", "KRW");
        insertFinalWeather(kosdaqMarket, TARGET_DATE, "70", 1);
        insertFinalWeather(kosdaqBio, TARGET_DATE, "11", 1);

        Long usMarket = insertSeries("US:SPX", "S&P 500", "MARKET", "SPX", "kis.ovrs.idxcode.N", "NYSE", "USD");
        insertFinalWeather(usMarket, TARGET_DATE, "88", 1);

        int published = transaction.execute(status -> outboxService.publishIfCompleteAndCurrent(TARGET_DATE));

        assertThat(published).isEqualTo(2);
        assertThat(savedOutboxEvents).hasSize(2);
        assertThat(savedOutboxEvents).allSatisfy(event ->
                assertThat(event.getTopic()).isEqualTo(KafkaTopicConfig.MARKET_SCORE_CALCULATED_TOPIC));

        MarketScoreCalculatedEvent kospiEvent = objectMapper.readValue(
                savedOutboxEvents.get(0).getPayload(), MarketScoreCalculatedEvent.class);
        MarketScoreCalculatedEvent kosdaqEvent = objectMapper.readValue(
                savedOutboxEvents.get(1).getPayload(), MarketScoreCalculatedEvent.class);

        var kospiApi = marketWeatherService.getLatestMarketWeather("KOSPI").orElseThrow();
        var kosdaqApi = marketWeatherService.getLatestMarketWeather("KOSDAQ").orElseThrow();

        assertThat(kospiEvent.eventKey()).isEqualTo("KOSPI:2026-11-18");
        assertThat(kospiEvent.marketSeriesId()).isEqualTo(kospiMarket);
        assertThat(kospiEvent.overallScore()).isEqualTo(kospiApi.weatherScore()).isEqualTo(61);
        assertThat(kospiEvent.sectorScores()).extracting(MarketScoreCalculatedEvent.SectorScore::code)
                .containsExactlyInAnyOrder("0002", "0003");

        assertThat(kosdaqEvent.eventKey()).isEqualTo("KOSDAQ:2026-11-18");
        assertThat(kosdaqEvent.marketSeriesId()).isEqualTo(kosdaqMarket);
        assertThat(kosdaqEvent.overallScore()).isEqualTo(kosdaqApi.weatherScore()).isEqualTo(41);
        assertThat(kosdaqEvent.sectorScores()).extracting(MarketScoreCalculatedEvent.SectorScore::code)
                .containsExactlyInAnyOrder("1001", "1002");
    }

    @Test
    void skips_partial_provisional_and_stale_snapshots_without_falling_back_to_previous_day() {
        Long kospiMarket = insertSeries("KOSPI:0001", "KOSPI", "MARKET", "0001", "kis.idxcode.KOSPI", "KOSPI", "KRW");
        Long kospiElectronics = insertSeries("KOSPI:0002", "전기전자", "SECTOR", null, "kis.idxcode.KOSPI", "0002", "KOSPI", "KRW");
        Long kospiFinance = insertSeries("KOSPI:0003", "금융", "SECTOR", null, "kis.idxcode.KOSPI", "0003", "KOSPI", "KRW");

        // Previous day is complete, so latestWeatherDate would return PREVIOUS_DATE,
        // but publishing for TARGET_DATE must never fall back to PREVIOUS_DATE.
        insertFinalWeather(kospiMarket, PREVIOUS_DATE, "70", 1);
        insertFinalWeather(kospiElectronics, PREVIOUS_DATE, "80", 1);
        insertFinalWeather(kospiFinance, PREVIOUS_DATE, "60", 1);

        // Partial on TARGET_DATE (kospiFinance missing)
        insertFinalWeather(kospiMarket, TARGET_DATE, "75", 1);
        insertFinalWeather(kospiElectronics, TARGET_DATE, "90", 1);
        assertThat(outboxService.publishIfCompleteAndCurrent(TARGET_DATE)).isZero();
        assertThat(savedOutboxEvents).isEmpty();

        // PROVISIONAL on TARGET_DATE
        jdbc.update("""
                INSERT INTO index_daily(series_id, trade_date, close_value, price_status, price_source, collected_at)
                VALUES (?, ?, 100, 'PROVISIONAL', 'KIS:test', now())
                """, kospiFinance, TARGET_DATE);
        String financeManifest = """
                {"source":"index_daily","seriesId":%d,"targetDate":"%s",
                 "observations":[{"date":"%s","revision":1}]}
                """.formatted(kospiFinance, TARGET_DATE, TARGET_DATE);
        jdbc.update("""
                INSERT INTO index_weather(series_id, trade_date, score, status, score_version, input_manifest, calculated_at)
                VALUES (?, ?, 40, 'FINAL', 'market-weather-v1', ?::jsonb, now())
                """, kospiFinance, TARGET_DATE, financeManifest);
        assertThat(outboxService.publishIfCompleteAndCurrent(TARGET_DATE)).isZero();
        assertThat(savedOutboxEvents).isEmpty();

        // Make FINAL, then bump index_daily revision to make index_weather stale
        jdbc.update("UPDATE index_daily SET price_status = 'FINAL', revision = 2 WHERE series_id = ? AND trade_date = ?",
                kospiFinance, TARGET_DATE);
        assertThat(outboxService.publishIfCompleteAndCurrent(TARGET_DATE)).isZero();
        assertThat(savedOutboxEvents).isEmpty();
    }

    @Test
    void forty_sectors_with_252_day_manifests_stay_compact_well_under_kafka_1mb_limit() throws Exception {
        Long kospiMarket = insertSeries("KOSPI:0001", "KOSPI", "MARKET", "0001", "kis.idxcode.KOSPI", "KOSPI", "KRW");
        insertFinalWeatherWith252Observations(kospiMarket, TARGET_DATE, "75");
        for (int i = 2; i <= 41; i++) {
            String code = String.format("%04d", i);
            Long sectorSeries = insertSeries("KOSPI:" + code, "섹터" + code, "SECTOR", null,
                    "kis.idxcode.KOSPI", code, "KOSPI", "KRW");
            insertFinalWeatherWith252Observations(sectorSeries, TARGET_DATE, String.valueOf(50 + (i % 40)));
        }

        int published = transaction.execute(status -> outboxService.publishIfCompleteAndCurrent(TARGET_DATE));

        assertThat(published).isEqualTo(1);
        assertThat(savedOutboxEvents).hasSize(1);
        byte[] payloadBytes = savedOutboxEvents.getFirst().getPayload().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(payloadBytes.length).isLessThan(32_768);
        MarketScoreCalculatedEvent event = objectMapper.readValue(
                savedOutboxEvents.getFirst().getPayload(), MarketScoreCalculatedEvent.class);
        assertThat(event.sectorScores()).hasSize(40);
        assertThat(indexDailyReadAdapter.krMarketTypeForSeries(kospiMarket)).contains("KOSPI");
    }

    @Test
    void krMarketTypeForSeries_distinguishes_kospi_kosdaq_and_excludes_us_or_out_of_range() {
        Long kospiMarket = insertSeries("KOSPI:0001", "KOSPI", "MARKET", "0001", "kis.idxcode.KOSPI", "KOSPI", "KRW");
        Long kospiSector = insertSeries("KOSPI:0002", "전기전자", "SECTOR", null, "kis.idxcode.KOSPI", "0002", "KOSPI", "KRW");
        Long kosdaqMarket = insertSeries("KOSDAQ:1001", "KOSDAQ", "MARKET", "1001", "kis.idxcode.KOSDAQ", "KOSDAQ", "KRW");
        Long kosdaqSector = insertSeries("KOSDAQ:1002", "바이오", "SECTOR", null, "kis.idxcode.KOSDAQ", "1002", "KOSDAQ", "KRW");
        Long outOfRange = insertSeries("KOSPI:2001", "KOSPI 200", "SECTOR", null, "kis.idxcode.KOSPI", "2001", "KOSPI", "KRW");
        Long usMarket = insertSeries("US:SPX", "S&P 500", "MARKET", "SPX", "kis.ovrs.idxcode.N", "NYSE", "USD");

        assertThat(indexDailyReadAdapter.krMarketTypeForSeries(kospiMarket)).contains("KOSPI");
        assertThat(indexDailyReadAdapter.krMarketTypeForSeries(kospiSector)).contains("KOSPI");
        assertThat(indexDailyReadAdapter.krMarketTypeForSeries(kosdaqMarket)).contains("KOSDAQ");
        assertThat(indexDailyReadAdapter.krMarketTypeForSeries(kosdaqSector)).contains("KOSDAQ");
        assertThat(indexDailyReadAdapter.krMarketTypeForSeries(outOfRange)).isEmpty();
        assertThat(indexDailyReadAdapter.krMarketTypeForSeries(usMarket)).isEmpty();
    }

    private void insertFinalWeatherWith252Observations(Long seriesId, LocalDate date, String score) {
        StringBuilder obs = new StringBuilder("[");
        for (int i = 0; i < 252; i++) {
            LocalDate obsDate = (i == 251) ? date : date.minusDays(251L - i);
            jdbc.update("""
                    INSERT INTO index_daily(series_id, trade_date, close_value, price_status, price_source, collected_at, revision)
                    VALUES (?, ?, 100, 'FINAL', 'KIS:test', now(), 1)
                    """, seriesId, obsDate);
            if (i > 0) obs.append(',');
            obs.append("{\"date\":\"").append(obsDate)
                    .append("\",\"revision\":1,\"advanceCount\":100,\"declineCount\":50,")
                    .append("\"unchangedCount\":10,\"upperLimitCount\":2,\"lowerLimitCount\":1,")
                    .append("\"ma20Disparity\":1.012345,\"advanceDeclineRatio\":200.00,\"rsi14\":55.1234}");
        }
        obs.append(']');
        String manifest = """
                {"source":"index_daily","seriesId":%d,"targetDate":"%s","observations":%s}
                """.formatted(seriesId, date, obs);
        jdbc.update("""
                INSERT INTO index_weather(series_id, trade_date, score, status, score_version, input_manifest, calculated_at)
                VALUES (?, ?, ?, 'FINAL', 'market-weather-v1', ?::jsonb, now())
                """, seriesId, date, new BigDecimal(score), manifest);
    }

    private Long insertSeries(String indexKey, String name, String kind, String publicCode,
            String namespace, String calendarMarket, String currency) {
        return insertSeries(indexKey, name, kind, publicCode, namespace,
                publicCode != null ? publicCode : indexKey.split(":")[1], calendarMarket, currency);
    }

    private Long insertSeries(String indexKey, String name, String kind, String publicCode,
            String namespace, String providerSeriesCode, String calendarMarket, String currency) {
        Long indexId = jdbc.queryForObject("""
                INSERT INTO market_index(index_key, name, kind, public_benchmark_code)
                VALUES (?, ?, ?, ?) RETURNING id
                """, Long.class, indexKey, name, kind, publicCode);
        return jdbc.queryForObject("""
                INSERT INTO index_series(index_id, provider, provider_namespace, provider_series_code,
                    calendar_market_code, return_basis, dividend_basis, currency, is_canonical)
                VALUES (?, 'KIS', ?, ?, ?, 'PRICE', 'NONE', ?, true) RETURNING id
                """, Long.class, indexId, namespace, providerSeriesCode, calendarMarket, currency);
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
