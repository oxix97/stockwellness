package org.stockwellness.application.service.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.github.resilience4j.ratelimiter.RateLimiter;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.stockwellness.adapter.out.external.kis.adapter.KisDailyPriceAdapter;
import org.stockwellness.adapter.out.external.kis.adapter.KisHolidayAdapter;
import org.stockwellness.adapter.out.external.kis.dto.KisOverseasStockDailyPrice;
import org.stockwellness.application.port.out.stock.EodStockInvestorTradePort;
import org.stockwellness.application.port.out.stock.EodStockPricePort;
import org.stockwellness.application.port.out.stock.IndexDailyPort;
import org.stockwellness.application.port.out.stock.TradingCalendarPort;
import org.stockwellness.domain.stock.Currency;
import org.stockwellness.domain.stock.MarketType;
import org.stockwellness.domain.stock.Stock;
import org.stockwellness.domain.stock.StockSector;
import org.stockwellness.domain.stock.StockStatus;
import org.stockwellness.domain.stock.TradingCalendar;
import org.stockwellness.domain.stock.insight.BenchmarkDataStatus;
import org.stockwellness.domain.stock.insight.IndexDaily;
import org.stockwellness.domain.stock.insight.IndexSeries;
import org.stockwellness.domain.stock.insight.MarketIndex;
import org.stockwellness.domain.stock.price.EodStockInvestorTradeDaily;
import org.stockwellness.domain.stock.price.EodStockPrice;
import org.stockwellness.domain.stock.price.InvestorSourceType;
import org.stockwellness.domain.stock.price.StockPriceAdjustment;

@ExtendWith(MockitoExtension.class)
class KisSourceContractFixtureTest {
    private static final BigDecimal MILLION = new BigDecimal("1000000");

    @Mock private EodStockPricePort eodStockPricePort;
    @Mock private EodStockInvestorTradePort eodStockInvestorTradePort;
    @Mock private IndexDailyPort indexDailyPort;
    @Mock private TradingCalendarPort tradingCalendarPort;

    private MockRestServiceServer mockServer;
    private KisDailyPriceAdapter kisDailyPriceAdapter;
    private KisHolidayAdapter kisHolidayAdapter;
    private ObjectMapper jsonMapper;

    @BeforeEach
    void setUp() {
        jsonMapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

        ObjectMapper kisMapper = jsonMapper.copy()
                .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);

        RestClient.Builder builder = RestClient.builder()
                .baseUrl("https://openapi.koreainvestment.com:9443")
                .messageConverters(converters ->
                        converters.addFirst(new MappingJackson2HttpMessageConverter(kisMapper)));
        mockServer = MockRestServiceServer.bindTo(builder).build();
        RestClient restClient = builder.build();

        kisDailyPriceAdapter = new KisDailyPriceAdapter(restClient, RateLimiter.ofDefaults("kisSourceContractTest"));
        kisHolidayAdapter = new KisHolidayAdapter(
                restClient, jsonMapper, RateLimiter.ofDefaults("kisHolidaySourceContractTest"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void domestic_daily_raw_and_adjusted_fixtures_map_observations_and_promote_to_final_after_cutoff() throws IOException {
        JsonNode rawFixture = loadFixture("/kis/source-contract/domestic-daily-success.json");
        JsonNode adjustedFixture = loadFixture("/kis/source-contract/domestic-daily-adjusted-2026-11-12.json");
        assertValidMetadata(rawFixture, "/uapi/domestic-stock/v1/quotations/inquire-daily-itemchartprice", "FHKST03010100");
        assertValidMetadata(
                adjustedFixture, "/uapi/domestic-stock/v1/quotations/inquire-daily-itemchartprice", "FHKST03010100");

        LocalDate tradeDate = LocalDate.of(2026, 11, 12);
        Stock stock = samsung();
        given(tradingCalendarPort.findAll("KOSPI", tradeDate, tradeDate))
                .willReturn(List.of(regularOpenCalendar("KOSPI", tradeDate)));

        mockServer.expect(requestTo(containsString("/uapi/domestic-stock/v1/quotations/inquire-daily-itemchartprice")))
                .andExpect(requestTo(containsString("FID_COND_MRKT_DIV_CODE=J")))
                .andExpect(requestTo(containsString("FID_INPUT_ISCD=005930")))
                .andExpect(requestTo(containsString("FID_INPUT_DATE_1=20261112")))
                .andExpect(requestTo(containsString("FID_INPUT_DATE_2=20261112")))
                .andExpect(requestTo(containsString("FID_PERIOD_DIV_CODE=D")))
                .andExpect(requestTo(containsString("FID_ORG_ADJ_PRC=1")))
                .andExpect(header("tr_id", "FHKST03010100"))
                .andRespond(withSuccess(rawFixture.path("response").toString(), MediaType.APPLICATION_JSON));

        mockServer.expect(requestTo(containsString("/uapi/domestic-stock/v1/quotations/inquire-daily-itemchartprice")))
                .andExpect(requestTo(containsString("FID_COND_MRKT_DIV_CODE=J")))
                .andExpect(requestTo(containsString("FID_INPUT_ISCD=005930")))
                .andExpect(requestTo(containsString("FID_INPUT_DATE_1=20261112")))
                .andExpect(requestTo(containsString("FID_INPUT_DATE_2=20261112")))
                .andExpect(requestTo(containsString("FID_PERIOD_DIV_CODE=D")))
                .andExpect(requestTo(containsString("FID_ORG_ADJ_PRC=0")))
                .andExpect(header("tr_id", "FHKST03010100"))
                .andRespond(withSuccess(adjustedFixture.path("response").toString(), MediaType.APPLICATION_JSON));

        NewMarketDataSyncService service = serviceAt(Instant.parse("2026-11-13T00:00:00Z"));
        service.syncStockPrices(stock, tradeDate, tradeDate);

        ArgumentCaptor<List<EodStockPrice>> rawCaptor = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<List<StockPriceAdjustment>> adjustedCaptor = ArgumentCaptor.forClass(List.class);
        verify(eodStockPricePort).upsertObservations(rawCaptor.capture(), adjustedCaptor.capture());

        JsonNode rawRow = rawFixture.path("response").path("output2").get(0);
        assertThat(rawCaptor.getValue()).singleElement().satisfies(price -> {
            assertThat(price.getId().getTradeDate()).isEqualTo(tradeDate);
            assertThat(price.getDataStatus()).isEqualTo("FINAL");
            assertThat(price.getSource()).isEqualTo("KIS:FHKST03010100:RAW");
            assertThat(price.getOpenPrice()).isEqualByComparingTo(rawRow.path("stck_oprc").asText());
            assertThat(price.getHighPrice()).isEqualByComparingTo(rawRow.path("stck_hgpr").asText());
            assertThat(price.getLowPrice()).isEqualByComparingTo(rawRow.path("stck_lwpr").asText());
            assertThat(price.getClosePrice()).isEqualByComparingTo(rawRow.path("stck_clpr").asText());
            assertThat(price.getVolume()).isEqualTo(rawRow.path("acml_vol").asLong());
            assertThat(price.getTradingAmount()).isEqualByComparingTo(rawRow.path("acml_tr_pbmn").asText());
        });

        JsonNode adjRow = adjustedFixture.path("response").path("output2").get(0);
        assertThat(adjustedCaptor.getValue()).singleElement().satisfies(adj -> {
            assertThat(adj.getId().getTradeDate()).isEqualTo(tradeDate);
            assertThat(adj.getAdjustmentBasis()).isEqualTo("PROVIDER_ADJUSTED");
            assertThat(adj.getSource()).isEqualTo("KIS:FHKST03010100:ADJUSTED");
            assertThat(adj.getOpenPrice()).isEqualByComparingTo(adjRow.path("stck_oprc").asText());
            assertThat(adj.getOpenPrice().scale()).isEqualTo(4);
            assertThat(adj.getHighPrice()).isEqualByComparingTo(adjRow.path("stck_hgpr").asText());
            assertThat(adj.getLowPrice()).isEqualByComparingTo(adjRow.path("stck_lwpr").asText());
            assertThat(adj.getAdjustedClose()).isEqualByComparingTo(adjRow.path("stck_clpr").asText());
            assertThat(adj.getAdjustedClose().scale()).isEqualTo(4);
        });
        mockServer.verify();
    }

    @Test
    @SuppressWarnings("unchecked")
    void domestic_investor_daily_fixture_converts_million_won_to_won_and_promotes_to_final_after_cutoff() throws IOException {
        JsonNode fixture = loadFixture("/kis/source-contract/domestic-investor-daily-2026-11-13.json");
        assertValidMetadata(fixture, "/uapi/domestic-stock/v1/quotations/investor-trade-by-stock-daily", "FHPTJ04160001");
        assertThat(fixture.path("fixture_scope").asText()).isNotBlank();

        LocalDate tradeDate = LocalDate.of(2026, 11, 13);
        Stock stock = samsung();
        given(tradingCalendarPort.findAll("KOSPI", tradeDate, tradeDate))
                .willReturn(List.of(regularOpenCalendar("KOSPI", tradeDate)));

        mockServer.expect(requestTo(containsString("/uapi/domestic-stock/v1/quotations/investor-trade-by-stock-daily")))
                .andExpect(requestTo(containsString("FID_COND_MRKT_DIV_CODE=J")))
                .andExpect(requestTo(containsString("FID_INPUT_ISCD=005930")))
                .andExpect(requestTo(containsString("FID_INPUT_DATE_1=20261113")))
                .andExpect(requestTo(containsString("FID_ORG_ADJ_PRC=")))
                .andExpect(requestTo(containsString("FID_ETC_CLS_CODE=")))
                .andExpect(header("tr_id", "FHPTJ04160001"))
                .andExpect(header("custtype", "P"))
                .andRespond(withSuccess(fixture.path("response").toString(), MediaType.APPLICATION_JSON));

        NewMarketDataSyncService service = serviceAt(Instant.parse("2026-11-14T00:00:00Z"));
        service.syncStockInvestorTrades(stock, tradeDate, tradeDate);

        ArgumentCaptor<List<EodStockInvestorTradeDaily>> captor = ArgumentCaptor.forClass(List.class);
        verify(eodStockInvestorTradePort).upsert(captor.capture());

        List<EodStockInvestorTradeDaily> persisted = captor.getValue();
        assertThat(persisted).hasSize(InvestorSourceType.values().length).allSatisfy(row -> {
            assertThat(row.tradeDate()).isEqualTo(tradeDate);
            assertThat(row.dataStatus()).isEqualTo("FINAL");
            assertThat(row.source()).isEqualTo("KIS:FHPTJ04160001:J");
        });

        JsonNode targetRow = findOutputRowByDate(fixture.path("response").path("output2"), "stck_bsop_date", "20261113");
        Map<InvestorSourceType, String[]> fieldMap = investorFieldMapping();
        Map<InvestorSourceType, EodStockInvestorTradeDaily> byType = new EnumMap<>(InvestorSourceType.class);
        persisted.forEach(row -> byType.put(row.investorType(), row));
        assertThat(byType.keySet()).containsExactlyInAnyOrder(InvestorSourceType.values());

        for (InvestorSourceType type : InvestorSourceType.values()) {
            String[] fields = fieldMap.get(type);
            BigDecimal expectedQty = new BigDecimal(targetRow.path(fields[0]).asText()).setScale(6);
            BigDecimal expectedAmount = new BigDecimal(targetRow.path(fields[1]).asText())
                    .multiply(MILLION)
                    .setScale(2);
            EodStockInvestorTradeDaily actual = byType.get(type);
            assertThat(actual.netQuantity()).as("%s quantity", type).isEqualByComparingTo(expectedQty);
            assertThat(actual.netQuantity().scale()).isEqualTo(6);
            assertThat(actual.netAmount()).as("%s amount (million KRW -> KRW)", type).isEqualByComparingTo(expectedAmount);
            assertThat(actual.netAmount().scale()).isEqualTo(2);
        }
        mockServer.verify();
    }

    @Test
    @SuppressWarnings("unchecked")
    void domestic_index_daily_fixture_maps_index_daily_and_promotes_to_final_after_cutoff() throws IOException {
        JsonNode fixture = loadFixture("/kis/source-contract/domestic-index-daily-2026-11-12.json");
        assertValidMetadata(fixture, "/uapi/domestic-stock/v1/quotations/inquire-daily-indexchartprice", "FHKUP03500100");

        LocalDate tradeDate = LocalDate.of(2026, 11, 12);
        IndexSeries kospiSeries = new IndexSeries(
                MarketIndex.of("0001", "코스피", "0"),
                "KIS", "kis.idxcode.KOSPI", "0001", "KOSPI", "PRICE", "NONE", "KRW", true);
        given(tradingCalendarPort.findAll("KOSPI", tradeDate, tradeDate))
                .willReturn(List.of(regularOpenCalendar("KOSPI", tradeDate)));

        mockServer.expect(requestTo(containsString("/uapi/domestic-stock/v1/quotations/inquire-daily-indexchartprice")))
                .andExpect(requestTo(containsString("FID_COND_MRKT_DIV_CODE=U")))
                .andExpect(requestTo(containsString("FID_INPUT_ISCD=0001")))
                .andExpect(requestTo(containsString("FID_INPUT_DATE_1=20261112")))
                .andExpect(requestTo(containsString("FID_INPUT_DATE_2=20261112")))
                .andExpect(requestTo(containsString("FID_PERIOD_DIV_CODE=D")))
                .andExpect(header("tr_id", "FHKUP03500100"))
                .andExpect(header("custtype", "P"))
                .andRespond(withSuccess(fixture.path("response").toString(), MediaType.APPLICATION_JSON));

        NewMarketDataSyncService service = serviceAt(Instant.parse("2026-11-13T00:00:00Z"));
        service.syncIndexPrices(kospiSeries, tradeDate, tradeDate);

        ArgumentCaptor<List<IndexDaily>> captor = ArgumentCaptor.forClass(List.class);
        verify(indexDailyPort).upsert(captor.capture());

        JsonNode row = fixture.path("response").path("output2").get(0);
        assertThat(captor.getValue()).singleElement().satisfies(daily -> {
            assertThat(daily.getId().getTradeDate()).isEqualTo(tradeDate);
            assertThat(daily.getPriceStatus()).isEqualTo(BenchmarkDataStatus.FINAL);
            assertThat(daily.getPriceSourceApi()).isEqualTo("FHKUP03500100");
            assertThat(daily.getOpenPrice()).isEqualByComparingTo(row.path("bstp_nmix_oprc").asText());
            assertThat(daily.getOpenPrice().scale()).isEqualTo(4);
            assertThat(daily.getHighPrice()).isEqualByComparingTo(row.path("bstp_nmix_hgpr").asText());
            assertThat(daily.getLowPrice()).isEqualByComparingTo(row.path("bstp_nmix_lwpr").asText());
            assertThat(daily.getClosePrice()).isEqualByComparingTo(row.path("bstp_nmix_prpr").asText());
            assertThat(daily.getClosePrice().scale()).isEqualTo(4);
            assertThat(daily.getVolume()).isEqualTo(row.path("acml_vol").asLong());
            assertThat(daily.getTradingAmount()).isEqualByComparingTo(row.path("acml_tr_pbmn").asText());
            assertThat(daily.getTradingAmount().scale()).isEqualTo(2);
        });
        mockServer.verify();
    }

    @Test
    @SuppressWarnings("unchecked")
    void domestic_holiday_fixture_combines_csat_day_official_hours_and_regular_closed_days() throws IOException {
        JsonNode fixture = loadFixture("/kis/source-contract/domestic-holiday-2026-11-19.json");
        assertValidMetadata(fixture, "/uapi/domestic-stock/v1/quotations/chk-holiday", "CTCA0903R");
        assertThat(fixture.path("fixture_scope").asText()).isNotBlank();

        mockServer.expect(requestTo(containsString("/uapi/domestic-stock/v1/quotations/chk-holiday")))
                .andExpect(requestTo(containsString("BASS_DT=20261119")))
                .andExpect(requestTo(containsString("CTX_AREA_NK=")))
                .andExpect(requestTo(containsString("CTX_AREA_FK=")))
                .andExpect(header("tr_id", "CTCA0903R"))
                .andExpect(header("custtype", "P"))
                .andRespond(withSuccess(fixture.path("response").toString(), MediaType.APPLICATION_JSON));

        NewMarketDataSyncService service = serviceAt(Instant.parse("2026-11-19T12:00:00Z"));
        service.syncTradingCalendar(LocalDate.of(2026, 11, 19));

        ArgumentCaptor<List<TradingCalendar>> captor = ArgumentCaptor.forClass(List.class);
        verify(tradingCalendarPort).upsert(captor.capture());

        List<TradingCalendar> rows = captor.getValue();
        int expectedMarkets = 2;
        assertThat(rows).hasSize(fixture.path("response").path("output").size() * expectedMarkets);

        for (String market : List.of("KOSPI", "KOSDAQ")) {
            TradingCalendar csatDay = findCalendar(rows, market, LocalDate.of(2026, 11, 19));
            assertThat(csatDay.isTradingDay()).isTrue();
            assertThat(csatDay.getOpensAt()).isEqualTo(OffsetDateTime.parse("2026-11-19T10:00:00+09:00"));
            assertThat(csatDay.getClosesAt()).isEqualTo(OffsetDateTime.parse("2026-11-19T16:30:00+09:00"));
            assertThat(csatDay.getSource()).isEqualTo("KIS:CTCA0903R|KRX:OFFICIAL_OVERRIDE");

            TradingCalendar regularOpen = findCalendar(rows, market, LocalDate.of(2026, 11, 20));
            assertThat(regularOpen.isTradingDay()).isTrue();
            assertThat(regularOpen.getOpensAt()).isEqualTo(OffsetDateTime.parse("2026-11-20T09:00:00+09:00"));
            assertThat(regularOpen.getClosesAt()).isEqualTo(OffsetDateTime.parse("2026-11-20T15:30:00+09:00"));
            assertThat(regularOpen.getSource()).isEqualTo("KIS:CTCA0903R|KRX:REGULAR");

            for (LocalDate weekend : List.of(LocalDate.of(2026, 11, 21), LocalDate.of(2026, 11, 22))) {
                TradingCalendar closed = findCalendar(rows, market, weekend);
                assertThat(closed.isTradingDay()).isFalse();
                assertThat(closed.getOpensAt()).isNull();
                assertThat(closed.getClosesAt()).isNull();
            }
        }
        mockServer.verify();
    }

    @ParameterizedTest
    @CsvSource({
            "AAPL, NASDAQ, NAS, 336.1950, 342.5900, 336.0000, 342.0100, 39085316",
            "JPM, NYSE, NYS, , , , 305.9300, 9129081",
            "SPY, AMEX, AMS, , , , 731.4800, 49968944"
    })
    void overseas_stock_daily_fixture_maps_raw_prices_for_each_exchange(String ticker, MarketType market,
            String exchangeCode, BigDecimal open, BigDecimal high, BigDecimal low, BigDecimal close, long volume)
            throws IOException {
        JsonNode capture = rawOverseasCapture(ticker);
        mockServer.expect(requestTo(containsString("/uapi/overseas-price/v1/quotations/dailyprice")))
                .andExpect(requestTo(containsString("AUTH=")))
                .andExpect(requestTo(containsString("EXCD=" + exchangeCode)))
                .andExpect(requestTo(containsString("SYMB=" + ticker)))
                .andExpect(requestTo(containsString("GUBN=0")))
                .andExpect(requestTo(containsString("BYMD=20261221")))
                .andExpect(requestTo(containsString("MODP=0")))
                .andExpect(header("tr_id", "HHDFS76240000"))
                .andRespond(withSuccess(capture.toString(), MediaType.APPLICATION_JSON));

        List<KisOverseasStockDailyPrice> rows = kisDailyPriceAdapter.fetchOverseasStockDailyPrices(
                overseasStock(ticker, market), LocalDate.of(2026, 12, 21));

        mockServer.verify();
        assertThat(rows).hasSize(capture.path("output2").size());
        KisOverseasStockDailyPrice latest = rows.getFirst();
        assertThat(latest.baseDate()).isEqualTo(LocalDate.of(2026, 12, 21));
        if (open != null) {
            assertThat(latest.openPrice()).isEqualByComparingTo(open);
            assertThat(latest.highPrice()).isEqualByComparingTo(high);
            assertThat(latest.lowPrice()).isEqualByComparingTo(low);
        }
        assertThat(latest.closePrice()).isEqualByComparingTo(close);
        assertThat(latest.volume()).isEqualTo(volume);
    }

    @Test
    void overseas_stock_daily_maps_blank_values_to_null() {
        mockServer.expect(requestTo(containsString("SYMB=AAPL")))
                .andRespond(withSuccess("""
                        {"rt_cd":"0","output1":{},"output2":[
                          {"xymd":"20261221","open":"","high":"","low":"","clos":"","tvol":""}]}
                        """, MediaType.APPLICATION_JSON));

        assertThat(kisDailyPriceAdapter.fetchOverseasStockDailyPrices(
                overseasStock("AAPL", MarketType.NASDAQ), LocalDate.of(2026, 12, 21)))
                .containsExactly(new KisOverseasStockDailyPrice(
                        LocalDate.of(2026, 12, 21), null, null, null, null, null));
    }

    @Test
    void overseas_stock_daily_rejects_a_korean_stock_before_calling_kis() {
        assertThatThrownBy(() -> kisDailyPriceAdapter.fetchOverseasStockDailyPrices(
                samsung(), LocalDate.of(2026, 12, 21)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("KOSPI");
    }

    private JsonNode rawOverseasCapture(String ticker) throws IOException {
        for (JsonNode capture : loadFixture("/kis/source-contract/overseas-stock-daily-2026-12-21.json").path("captures")) {
            JsonNode request = capture.path("request");
            if (ticker.equals(request.path("SYMB").asText()) && "0".equals(request.path("MODP").asText())
                    && "20261221".equals(request.path("BYMD").asText())) {
                return capture;
            }
        }
        throw new IllegalStateException("No raw capture for " + ticker);
    }

    private static Stock overseasStock(String ticker, MarketType market) {
        return Stock.of(ticker, null, ticker, market, Currency.USD, null, StockStatus.ACTIVE);
    }

    private JsonNode loadFixture(String classpathPath) throws IOException {
        try (InputStream stream = getClass().getResourceAsStream(classpathPath)) {
            assertThat(stream).as("fixture %s", classpathPath).isNotNull();
            String raw = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            return jsonMapper.readTree(raw);
        }
    }

    private static void assertValidMetadata(JsonNode fixture, String expectedEndpoint, String expectedTrId) {
        assertThat(fixture.path("endpoint").asText()).isEqualTo(expectedEndpoint);
        assertThat(fixture.path("tr_id").asText()).isEqualTo(expectedTrId);
        assertThat(fixture.path("captured_response_sha256").asText()).matches("[0-9a-f]{64}");
        assertThat(Instant.parse(fixture.path("collected_at").asText())).isNotNull();
        assertThat(fixture.path("response").path("rt_cd").asText()).isEqualTo("0");
    }

    private static JsonNode findOutputRowByDate(JsonNode array, String field, String date) {
        for (JsonNode row : array) {
            if (date.equals(row.path(field).asText())) {
                return row;
            }
        }
        throw new AssertionError("Missing row for date " + date);
    }

    private static TradingCalendar findCalendar(List<TradingCalendar> rows, String market, LocalDate date) {
        return rows.stream()
                .filter(row -> market.equals(row.getMarketCode()) && date.equals(row.getTradeDate()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing calendar row for " + market + " " + date));
    }

    private NewMarketDataSyncService serviceAt(Instant instant) {
        return new NewMarketDataSyncService(
                kisDailyPriceAdapter,
                kisDailyPriceAdapter,
                kisHolidayAdapter,
                eodStockPricePort,
                eodStockInvestorTradePort,
                indexDailyPort,
                tradingCalendarPort,
                Clock.fixed(instant, ZoneOffset.UTC));
    }

    private static Stock samsung() {
        Stock stock = Stock.of("005930", "KR7005930003", "삼성전자", MarketType.KOSPI, Currency.KRW,
                StockSector.empty(), StockStatus.ACTIVE);
        ReflectionTestUtils.setField(stock, "id", 1L);
        return stock;
    }

    private static TradingCalendar regularOpenCalendar(String marketCode, LocalDate date) {
        ZoneId zone = ZoneId.of("Asia/Seoul");
        return TradingCalendar.of(
                marketCode,
                date,
                true,
                date.atTime(LocalTime.of(9, 0)).atZone(zone).toOffsetDateTime(),
                date.atTime(LocalTime.of(15, 30)).atZone(zone).toOffsetDateTime(),
                "KIS:CTCA0903R|KRX:REGULAR");
    }

    private static Map<InvestorSourceType, String[]> investorFieldMapping() {
        Map<InvestorSourceType, String[]> mapping = new EnumMap<>(InvestorSourceType.class);
        mapping.put(InvestorSourceType.FOREIGN, new String[]{"frgn_ntby_qty", "frgn_ntby_tr_pbmn"});
        mapping.put(InvestorSourceType.INSTITUTION_TOTAL, new String[]{"orgn_ntby_qty", "orgn_ntby_tr_pbmn"});
        mapping.put(InvestorSourceType.INDIVIDUAL, new String[]{"prsn_ntby_qty", "prsn_ntby_tr_pbmn"});
        mapping.put(InvestorSourceType.FINANCIAL_INVESTMENT, new String[]{"scrt_ntby_qty", "scrt_ntby_tr_pbmn"});
        mapping.put(InvestorSourceType.INSURANCE, new String[]{"insu_ntby_qty", "insu_ntby_tr_pbmn"});
        mapping.put(InvestorSourceType.TRUST, new String[]{"ivtr_ntby_qty", "ivtr_ntby_tr_pbmn"});
        mapping.put(InvestorSourceType.PRIVATE_FUND, new String[]{"pe_fund_ntby_vol", "pe_fund_ntby_tr_pbmn"});
        mapping.put(InvestorSourceType.BANK, new String[]{"bank_ntby_qty", "bank_ntby_tr_pbmn"});
        mapping.put(InvestorSourceType.PENSION, new String[]{"fund_ntby_qty", "fund_ntby_tr_pbmn"});
        mapping.put(InvestorSourceType.MERCHANT_BANK, new String[]{"mrbn_ntby_qty", "mrbn_ntby_tr_pbmn"});
        mapping.put(InvestorSourceType.OTHER_ORGANIZATION, new String[]{"etc_orgt_ntby_vol", "etc_orgt_ntby_tr_pbmn"});
        mapping.put(InvestorSourceType.OTHER_CORPORATE, new String[]{"etc_corp_ntby_vol", "etc_corp_ntby_tr_pbmn"});
        mapping.put(InvestorSourceType.OTHER, new String[]{"etc_ntby_qty", "etc_ntby_tr_pbmn"});
        return mapping;
    }
}
