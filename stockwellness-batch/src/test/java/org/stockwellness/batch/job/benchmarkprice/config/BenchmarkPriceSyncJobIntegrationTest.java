package org.stockwellness.batch.job.benchmarkprice.config;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobParameters;
import org.springframework.batch.core.JobParametersBuilder;
import org.springframework.batch.core.launch.JobLauncher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.stockwellness.adapter.out.external.kis.adapter.KisDailyPriceAdapter;
import org.stockwellness.adapter.out.external.kis.dto.KisDailySectorDetail;
import org.stockwellness.adapter.out.external.kis.dto.KisOverseasIndexDailyPrice;
import org.stockwellness.adapter.out.persistence.stock.TradingCalendarAdapter;
import org.stockwellness.adapter.out.persistence.stock.repository.IndexSeriesRepository;
import org.stockwellness.adapter.out.persistence.stock.repository.MarketIndexRepository;
import org.stockwellness.application.port.out.stock.BenchmarkPricePort;
import org.stockwellness.domain.stock.BenchmarkType;
import org.stockwellness.domain.stock.TradingCalendar;
import org.stockwellness.domain.stock.insight.IndexSeries;
import org.stockwellness.domain.stock.insight.MarketIndex;
import org.stockwellness.support.BatchIntegrationTestSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@Import(BenchmarkPriceSyncJobIntegrationTest.FixedClockConfig.class)
@DisplayName("BenchmarkPriceSyncJob 통합 테스트")
class BenchmarkPriceSyncJobIntegrationTest extends BatchIntegrationTestSupport {

    private static final Instant TEST_NOW = Instant.parse("2026-11-19T07:00:00Z"); // 2026-11-19 16:00:00 KST (수능일 16:30 마감 전)
    private static final ZoneId KOREA_ZONE = ZoneId.of("Asia/Seoul");
    private static final ZoneId US_ZONE = ZoneId.of("America/New_York");
    private static final LocalDate FIRST_DATE = LocalDate.of(2026, 11, 12);
    private static final LocalDate SECOND_DATE = LocalDate.of(2026, 11, 13);

    @TestConfiguration
    static class FixedClockConfig {
        @Bean
        Clock benchmarkTestClock() {
            return Clock.fixed(TEST_NOW, ZoneOffset.UTC);
        }
    }

    @Autowired
    private JobLauncher jobLauncher;

    @Autowired
    @Qualifier("benchmarkPriceSyncJob")
    private Job job;

    @Autowired
    private MarketIndexRepository marketIndexRepository;

    @Autowired
    private IndexSeriesRepository indexSeriesRepository;

    @Autowired
    private BenchmarkPricePort benchmarkPricePort;

    @Autowired
    private TradingCalendarAdapter tradingCalendarAdapter;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private KisDailyPriceAdapter kisDailyPriceAdapter;

    @BeforeEach
    void seedCanonicalBenchmarkSeries() {
        seedDomestic("0001", "KOSPI", "0", "KOSPI");
        seedDomestic("1001", "KOSDAQ", "1", "KOSDAQ");
        seedDomestic("2001", "KOSPI 200", "2", "KOSPI");
        seedDomestic("3003", "KOSDAQ 150", "3", "KOSDAQ");
        seedOverseas("US:SPX", "S&P 500", "SPX", "NYSE");
        seedOverseas("US:NDX", "NASDAQ 100", "NDX", "NASDAQ");
        seedOverseas("US:DJI", "Dow Jones Industrial", ".DJI", "NYSE");
    }

    @Test
    @DisplayName("완료된 세션의 지수 시세 동기화 배치가 canonical 경로로 성공 실행된다")
    void benchmarkPriceSyncJob_Success() throws Exception {
        seedCompletedCalendars(FIRST_DATE, SECOND_DATE);
        given(kisDailyPriceAdapter.fetchRawIndexDailyPrices(anyString(), eq(FIRST_DATE), eq(SECOND_DATE)))
                .willReturn(List.of(
                        domesticRow(FIRST_DATE, "2500.00"),
                        domesticRow(SECOND_DATE, "2520.00")
                ));
        given(kisDailyPriceAdapter.fetchOverseasIndexDailyPrices(anyString(), eq(FIRST_DATE), eq(SECOND_DATE)))
                .willReturn(List.of(
                        overseasRow(FIRST_DATE, "5300.00"),
                        overseasRow(SECOND_DATE, "5350.00")
                ));

        JobExecution jobExecution = jobLauncher.run(job, jobParameters("20261112", "20261113", null));

        assertThat(jobExecution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(jdbcTemplate.queryForObject("select count(*) from index_daily", Integer.class)).isEqualTo(14);
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from index_daily where price_status = 'PROVISIONAL'", Integer.class)).isEqualTo(14);
        for (String code : List.of("0001", "1001", "2001", "3003")) {
            verify(kisDailyPriceAdapter).fetchRawIndexDailyPrices(code, FIRST_DATE, SECOND_DATE);
        }
        for (String code : List.of("SPX", "NDX", ".DJI")) {
            verify(kisDailyPriceAdapter).fetchOverseasIndexDailyPrices(code, FIRST_DATE, SECOND_DATE);
        }
    }

    @Test
    @DisplayName("ISO 날짜 파라미터와 market 필터(KR/US)를 지원한다")
    void benchmarkPriceSyncJob_acceptsIsoDateParameters_andSupportsMarketFilter() throws Exception {
        seedCompletedCalendars(FIRST_DATE, SECOND_DATE);
        given(kisDailyPriceAdapter.fetchRawIndexDailyPrices(anyString(), eq(FIRST_DATE), eq(SECOND_DATE)))
                .willReturn(List.of(
                        domesticRow(FIRST_DATE, "2500.00"),
                        domesticRow(SECOND_DATE, "2520.00")
                ));
        given(kisDailyPriceAdapter.fetchOverseasIndexDailyPrices(anyString(), eq(FIRST_DATE), eq(SECOND_DATE)))
                .willReturn(List.of(
                        overseasRow(FIRST_DATE, "5300.00"),
                        overseasRow(SECOND_DATE, "5350.00")
                ));

        JobExecution krExecution = jobLauncher.run(job, jobParameters("2026-11-12", "2026-11-13", "KR"));

        assertThat(krExecution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(jdbcTemplate.queryForObject("select count(*) from index_daily", Integer.class)).isEqualTo(8);
        verify(kisDailyPriceAdapter, never()).fetchOverseasIndexDailyPrices(anyString(), any(), any());

        org.mockito.Mockito.clearInvocations(kisDailyPriceAdapter);

        JobExecution usExecution = jobLauncher.run(job, jobParameters("2026-11-12", "2026-11-13", "US"));

        assertThat(usExecution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(jdbcTemplate.queryForObject("select count(*) from index_daily", Integer.class)).isEqualTo(14);
        verify(kisDailyPriceAdapter, never()).fetchRawIndexDailyPrices(anyString(), any(), any());
    }

    @Test
    @DisplayName("같은 Job 재실행 시 이전 실행의 미래 종가를 과거 기준일에 사용하지 않는다")
    void benchmarkPriceSyncJob_rerunDoesNotReuseFutureCloseFromPreviousExecution() throws Exception {
        seedCompletedCalendars(FIRST_DATE, SECOND_DATE);
        given(kisDailyPriceAdapter.fetchRawIndexDailyPrices(anyString(), eq(FIRST_DATE), eq(SECOND_DATE)))
                .willReturn(List.of(
                        domesticRow(FIRST_DATE, "100.00"),
                        domesticRow(SECOND_DATE, "110.00")
                ));
        given(kisDailyPriceAdapter.fetchOverseasIndexDailyPrices(anyString(), eq(FIRST_DATE), eq(SECOND_DATE)))
                .willReturn(List.of(
                        overseasRow(FIRST_DATE, "100.00"),
                        overseasRow(SECOND_DATE, "110.00")
                ));

        JobExecution firstRun = jobLauncher.run(job, jobParameters("20261112", "20261113", null));
        assertThat(firstRun.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(changeRate(BenchmarkType.KOSPI_200.getTicker(), SECOND_DATE)).isEqualByComparingTo("10");

        JobExecution rerun = jobLauncher.run(job, jobParameters("20261112", "20261113", null));

        assertThat(rerun.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(changeRate(BenchmarkType.KOSPI_200.getTicker(), FIRST_DATE)).isNull();
    }

    @Test
    @DisplayName("필수 날짜 파라미터가 누락되면 DateUtil.today()로 대체하지 않고 fail-closed 실패한다")
    void benchmarkPriceSyncJob_failsClosedWhenDatesMissing() throws Exception {
        JobParameters missingDates = new JobParametersBuilder()
                .addLong("timestamp", System.nanoTime())
                .toJobParameters();

        JobExecution execution = jobLauncher.run(job, missingDates);

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.FAILED);
        verify(kisDailyPriceAdapter, never()).fetchRawIndexDailyPrices(anyString(), any(), any());
        verify(kisDailyPriceAdapter, never()).fetchOverseasIndexDailyPrices(anyString(), any(), any());
    }

    @Test
    @DisplayName("trading_calendar가 없으면 KIS를 호출하지 않고 fail-closed 실패한다")
    void benchmarkPriceSyncJob_failsClosedWhenTradingCalendarMissing() throws Exception {
        JobExecution execution = jobLauncher.run(job, jobParameters("20261112", "20261113", null));

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.FAILED);
        verify(kisDailyPriceAdapter, never()).fetchRawIndexDailyPrices(anyString(), any(), any());
        verify(kisDailyPriceAdapter, never()).fetchOverseasIndexDailyPrices(anyString(), any(), any());
        assertThat(jdbcTemplate.queryForObject("select count(*) from index_daily", Integer.class)).isZero();
    }

    @Test
    @DisplayName("수능일 장 종료 전(16:00 KST < 16:30 KST)이거나 closes_at이 누락되면 fail-closed 실패한다")
    void benchmarkPriceSyncJob_failsClosedWhenSessionIncompleteOrCloseTimeUnknown() throws Exception {
        LocalDate csatDate = LocalDate.of(2026, 11, 19);
        tradingCalendarAdapter.upsert(List.of(
                TradingCalendar.of("KOSPI", csatDate, true,
                        csatDate.atTime(LocalTime.of(10, 0)).atZone(KOREA_ZONE).toOffsetDateTime(),
                        csatDate.atTime(LocalTime.of(16, 30)).atZone(KOREA_ZONE).toOffsetDateTime(),
                        "test:csat-open"),
                TradingCalendar.of("KOSDAQ", csatDate, true,
                        csatDate.atTime(LocalTime.of(10, 0)).atZone(KOREA_ZONE).toOffsetDateTime(),
                        csatDate.atTime(LocalTime.of(16, 30)).atZone(KOREA_ZONE).toOffsetDateTime(),
                        "test:csat-open")
        ));

        JobExecution beforeCsatClose = jobLauncher.run(job, jobParameters("20261119", "20261119", "KR"));

        assertThat(beforeCsatClose.getStatus()).isEqualTo(BatchStatus.FAILED);
        verify(kisDailyPriceAdapter, never()).fetchRawIndexDailyPrices(anyString(), any(), any());
        assertThat(jdbcTemplate.queryForObject("select count(*) from index_daily", Integer.class)).isZero();

        tradingCalendarAdapter.upsert(List.of(
                TradingCalendar.of("KOSPI", FIRST_DATE, true, null, null, "test:missing-close"),
                TradingCalendar.of("KOSDAQ", FIRST_DATE, true, null, null, "test:missing-close")
        ));

        JobExecution unknownClose = jobLauncher.run(job, jobParameters("20261112", "20261112", "KR"));

        assertThat(unknownClose.getStatus()).isEqualTo(BatchStatus.FAILED);
        verify(kisDailyPriceAdapter, never()).fetchRawIndexDailyPrices(anyString(), any(), any());
        assertThat(jdbcTemplate.queryForObject("select count(*) from index_daily", Integer.class)).isZero();
    }

    @Test
    @DisplayName("KIS가 요청 영업일 일부를 누락하면 INCOMPLETE 저장 후 fail-closed 실패한다")
    void benchmarkPriceSyncJob_failsClosedWhenKisReturnsIncompleteObservation() throws Exception {
        seedCompletedCalendars(FIRST_DATE, SECOND_DATE);
        given(kisDailyPriceAdapter.fetchRawIndexDailyPrices(eq("0001"), eq(FIRST_DATE), eq(SECOND_DATE)))
                .willReturn(List.of(domesticRow(FIRST_DATE, "2500.00")));
        given(kisDailyPriceAdapter.fetchRawIndexDailyPrices(eq("1001"), eq(FIRST_DATE), eq(SECOND_DATE)))
                .willReturn(List.of(domesticRow(FIRST_DATE, "800.00"), domesticRow(SECOND_DATE, "810.00")));
        given(kisDailyPriceAdapter.fetchRawIndexDailyPrices(eq("2001"), eq(FIRST_DATE), eq(SECOND_DATE)))
                .willReturn(List.of(domesticRow(FIRST_DATE, "330.00"), domesticRow(SECOND_DATE, "335.00")));
        given(kisDailyPriceAdapter.fetchRawIndexDailyPrices(eq("3003"), eq(FIRST_DATE), eq(SECOND_DATE)))
                .willReturn(List.of(domesticRow(FIRST_DATE, "1200.00"), domesticRow(SECOND_DATE, "1210.00")));

        JobExecution execution = jobLauncher.run(job, jobParameters("20261112", "20261113", "KR"));

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from index_daily where price_status = 'INCOMPLETE'", Integer.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("일부 지수 조회가 실패하면 다른 지수가 성공해도 fail-closed 실패한다")
    void benchmarkPriceSyncJob_failsClosedOnPartialBenchmarkFailure() throws Exception {
        seedCompletedCalendars(FIRST_DATE, SECOND_DATE);
        given(kisDailyPriceAdapter.fetchRawIndexDailyPrices(eq("0001"), eq(FIRST_DATE), eq(SECOND_DATE)))
                .willThrow(new IllegalStateException("국내 지수 응답 오류"));
        given(kisDailyPriceAdapter.fetchRawIndexDailyPrices(eq("1001"), eq(FIRST_DATE), eq(SECOND_DATE)))
                .willReturn(List.of(domesticRow(FIRST_DATE, "800.00"), domesticRow(SECOND_DATE, "810.00")));
        given(kisDailyPriceAdapter.fetchRawIndexDailyPrices(eq("2001"), eq(FIRST_DATE), eq(SECOND_DATE)))
                .willReturn(List.of(domesticRow(FIRST_DATE, "330.00"), domesticRow(SECOND_DATE, "335.00")));
        given(kisDailyPriceAdapter.fetchRawIndexDailyPrices(eq("3003"), eq(FIRST_DATE), eq(SECOND_DATE)))
                .willReturn(List.of(domesticRow(FIRST_DATE, "1200.00"), domesticRow(SECOND_DATE, "1210.00")));
        given(kisDailyPriceAdapter.fetchOverseasIndexDailyPrices(anyString(), eq(FIRST_DATE), eq(SECOND_DATE)))
                .willReturn(List.of(overseasRow(FIRST_DATE, "5300.00"), overseasRow(SECOND_DATE, "5350.00")));

        JobExecution allMarketFailure = jobLauncher.run(job, jobParameters("20261112", "20261113", null));

        assertThat(allMarketFailure.getStatus()).isEqualTo(BatchStatus.FAILED);
    }

    @Test
    @DisplayName("동기화할 canonical IndexSeries가 없으면 fail-closed 실패한다")
    void benchmarkPriceSyncJob_failsClosedWhenNoCanonicalBenchmarkSeriesConfigured() throws Exception {
        seedCompletedCalendars(FIRST_DATE, SECOND_DATE);
        indexSeriesRepository.deleteAllInBatch();

        JobExecution execution = jobLauncher.run(job, jobParameters("20261112", "20261113", null));

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.FAILED);
        verify(kisDailyPriceAdapter, never()).fetchRawIndexDailyPrices(anyString(), any(), any());
        verify(kisDailyPriceAdapter, never()).fetchOverseasIndexDailyPrices(anyString(), any(), any());
    }

    private JobParameters jobParameters(String startDate, String endDate, String market) {
        JobParametersBuilder builder = new JobParametersBuilder()
                .addString("startDate", startDate)
                .addString("endDate", endDate)
                .addLong("timestamp", System.nanoTime());
        if (market != null) {
            builder.addString("market", market);
        }
        return builder.toJobParameters();
    }

    private BigDecimal changeRate(String ticker, LocalDate baseDate) {
        return benchmarkPricePort.findByTickerAndBaseDate(ticker, baseDate)
                .orElseThrow().getChangeRate();
    }

    private void seedCompletedCalendars(LocalDate... dates) {
        for (LocalDate date : dates) {
            tradingCalendarAdapter.upsert(List.of(
                    TradingCalendar.of("KOSPI", date, true,
                            date.atTime(LocalTime.of(9, 0)).atZone(KOREA_ZONE).toOffsetDateTime(),
                            date.atTime(LocalTime.of(15, 30)).atZone(KOREA_ZONE).toOffsetDateTime(),
                            "test:completed"),
                    TradingCalendar.of("KOSDAQ", date, true,
                            date.atTime(LocalTime.of(9, 0)).atZone(KOREA_ZONE).toOffsetDateTime(),
                            date.atTime(LocalTime.of(15, 30)).atZone(KOREA_ZONE).toOffsetDateTime(),
                            "test:completed"),
                    TradingCalendar.of("NYSE", date, true,
                            date.atTime(LocalTime.of(9, 30)).atZone(US_ZONE).toOffsetDateTime(),
                            date.atTime(LocalTime.of(16, 0)).atZone(US_ZONE).toOffsetDateTime(),
                            "test:completed"),
                    TradingCalendar.of("NASDAQ", date, true,
                            date.atTime(LocalTime.of(9, 30)).atZone(US_ZONE).toOffsetDateTime(),
                            date.atTime(LocalTime.of(16, 0)).atZone(US_ZONE).toOffsetDateTime(),
                            "test:completed")
            ));
        }
    }

    private void seedDomestic(String code, String name, String division, String calendarMarket) {
        MarketIndex index = marketIndexRepository.saveAndFlush(MarketIndex.of(code, name, division));
        indexSeriesRepository.saveAndFlush(new IndexSeries(index, "KIS", "kis.idxcode." + calendarMarket,
                code, calendarMarket, "PRICE", "NONE", "KRW", true));
    }

    private void seedOverseas(String key, String name, String code, String calendarMarket) {
        MarketIndex index = marketIndexRepository.saveAndFlush(MarketIndex.ofOverseasBenchmark(key, name, code));
        indexSeriesRepository.saveAndFlush(new IndexSeries(index, "KIS", "kis.ovrs.idxcode.N",
                code, calendarMarket, "PRICE", "NONE", "USD", true));
    }

    private KisDailySectorDetail domesticRow(LocalDate date, String close) {
        BigDecimal closeVal = new BigDecimal(close);
        return new KisDailySectorDetail(
                date.format(DateTimeFormatter.BASIC_ISO_DATE),
                close,
                "0.00",
                "3",
                "0.00",
                "1000000",
                "2500000000",
                closeVal.subtract(BigDecimal.ONE).toPlainString(),
                closeVal.add(BigDecimal.ONE).toPlainString(),
                closeVal.subtract(BigDecimal.TEN).toPlainString()
        );
    }

    private KisOverseasIndexDailyPrice overseasRow(LocalDate date, String close) {
        BigDecimal closeVal = new BigDecimal(close);
        return new KisOverseasIndexDailyPrice(
                date.format(DateTimeFormatter.BASIC_ISO_DATE),
                close,
                closeVal.subtract(BigDecimal.ONE).toPlainString(),
                closeVal.add(BigDecimal.ONE).toPlainString(),
                closeVal.subtract(BigDecimal.TEN).toPlainString(),
                "500000",
                "N"
        );
    }
}
