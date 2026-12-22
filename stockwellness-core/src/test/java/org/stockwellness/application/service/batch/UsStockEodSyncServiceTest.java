package org.stockwellness.application.service.batch;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.stockwellness.adapter.out.external.kis.dto.KisOverseasStockDailyPrice;
import org.stockwellness.application.port.out.external.kis.KisDailyPricePort;
import org.stockwellness.application.port.out.stock.EodStockPricePort;
import org.stockwellness.application.port.out.stock.StockPort;
import org.stockwellness.application.service.marketdata.UsMarketCalendar;
import org.stockwellness.domain.stock.Currency;
import org.stockwellness.domain.stock.MarketType;
import org.stockwellness.domain.stock.Stock;
import org.stockwellness.domain.stock.StockStatus;
import org.stockwellness.domain.stock.TradingCalendar;
import org.stockwellness.domain.stock.price.EodStockPrice;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class UsStockEodSyncServiceTest {
    private static final LocalDate END = LocalDate.of(2026, 12, 21);
    private static final Instant AFTER_CUTOFF = Instant.parse("2026-12-21T22:00:00Z");
    private static final UsMarketCalendar CALENDAR = new UsMarketCalendar();

    @Mock private KisDailyPricePort prices;
    @Mock private StockPort stocks;
    @Mock private EodStockPricePort eod;

    private final Map<String, List<EodStockPrice>> saved = new HashMap<>();
    /** AAPL만 다른 응답을 주고 나머지 29종목은 항상 정상 응답한다. */
    private Function<LocalDate, List<KisOverseasStockDailyPrice>> aapl = UsStockEodSyncServiceTest::page;

    @BeforeEach
    void setUp() {
        lenient().when(stocks.loadStocksByTickers(anyList())).thenReturn(List.of());
        lenient().when(prices.fetchOverseasStockDailyPrices(any(), any())).thenAnswer(invocation -> {
            Stock stock = invocation.getArgument(0);
            LocalDate baseDate = invocation.getArgument(1);
            return "AAPL".equals(stock.getTicker()) ? aapl.apply(baseDate) : page(baseDate);
        });
        lenient().doAnswer(invocation -> {
            List<EodStockPrice> records = invocation.getArgument(0);
            saved.put(records.getFirst().getStock().getTicker(), records);
            return null;
        }).when(eod).upsertObservations(anyList(), eq(List.of()));
    }

    @Test
    void target_file_matches_the_verified_exchange_table() {
        Map<MarketType, List<String>> tickers = UsStockEodSyncService.loadTargets().stream()
                .collect(Collectors.groupingBy(UsStockEodSyncService.UsStock::market,
                        Collectors.mapping(UsStockEodSyncService.UsStock::ticker, Collectors.toList())));

        assertThat(tickers).containsOnlyKeys(MarketType.NASDAQ, MarketType.NYSE, MarketType.AMEX);
        assertThat(tickers.get(MarketType.NASDAQ)).containsExactlyInAnyOrder("QQQ", "TLT", "AAPL", "MSFT", "NVDA",
                "AMZN", "GOOGL", "META", "TSLA", "AVGO", "COST", "NFLX", "WMT");
        assertThat(tickers.get(MarketType.NYSE)).containsExactlyInAnyOrder("JPM", "V", "MA", "LLY", "XOM", "JNJ",
                "PG", "HD", "KO");
        assertThat(tickers.get(MarketType.AMEX)).containsExactlyInAnyOrder("SPY", "VOO", "VTI", "DIA", "IWM",
                "SCHD", "AGG", "GLD");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "symbol,market,name\nAAPL,NASDAQ,Apple",
            "ticker,market,name\nAAPL,NASDAQ,Apple\nAAPL,NYSE,Apple",
            "ticker,market,name\nBRK.B,NYSE,Berkshire",
            "ticker,market,name\naapl,NASDAQ,Apple",
            "ticker,market,name\n005930,KOSPI,Samsung",
            "ticker,market,name\nAAPL,NASDAQ, ",
            "ticker,market,name\nAAPL,NASDAQ"
    })
    void invalid_target_files_are_rejected(String csv) {
        assertThatThrownBy(() -> UsStockEodSyncService.parseTargets(csv.lines().toList()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void registers_only_missing_targets() {
        Stock existing = stock("AAPL", MarketType.NASDAQ);
        given(existing);

        serviceAt(AFTER_CUTOFF).syncPrices(END, END);

        ArgumentCaptor<List<Stock>> registered = ArgumentCaptor.forClass(List.class);
        verify(stocks).saveAll(registered.capture());
        assertThat(registered.getValue()).hasSize(29)
                .allSatisfy(stock -> {
                    assertThat(stock.getCurrency()).isEqualTo(Currency.USD);
                    assertThat(stock.getStatus()).isEqualTo(StockStatus.ACTIVE);
                })
                .noneMatch(stock -> stock.getTicker().equals("AAPL"))
                .anySatisfy(stock -> {
                    assertThat(stock.getTicker()).isEqualTo("SPY");
                    assertThat(stock.getMarketType()).isEqualTo(MarketType.AMEX);
                });
        assertThat(saved.get("AAPL").getFirst().getStock()).isSameAs(existing);
    }

    @Test
    void a_ticker_registered_in_another_market_fails_without_blocking_the_rest() {
        given(stock("AAPL", MarketType.KOSPI));

        assertThatThrownBy(() -> serviceAt(AFTER_CUTOFF).syncPrices(END, END))
                .isInstanceOf(IllegalStateException.class).hasMessageEndingWith("for AAPL");

        assertThat(saved).hasSize(29).doesNotContainKey("AAPL");
        verify(prices, never()).fetchOverseasStockDailyPrices(argThat(stock -> stock.getTicker().equals("AAPL")), any());
    }

    @Test
    void saves_final_raw_prices_without_trading_amount() {
        serviceAt(AFTER_CUTOFF).syncPrices(END, END);

        assertThat(saved).hasSize(30);
        assertThat(saved.get("AAPL")).extracting(record -> record.getId().getTradeDate()).containsExactly(
                LocalDate.of(2026, 12, 15), LocalDate.of(2026, 12, 16), LocalDate.of(2026, 12, 17),
                LocalDate.of(2026, 12, 18), END);
        assertThat(saved.get("AAPL")).allSatisfy(record -> {
            assertThat(record.getId().getQuoteScope()).isEqualTo("REGULAR");
            assertThat(record.getSource()).isEqualTo("KIS:HHDFS76240000:RAW");
            assertThat(record.getDataStatus()).isEqualTo("FINAL");
            assertThat(record.getOpenPrice()).isEqualByComparingTo("10");
            assertThat(record.getHighPrice()).isEqualByComparingTo("12");
            assertThat(record.getLowPrice()).isEqualByComparingTo("9");
            assertThat(record.getClosePrice()).isEqualByComparingTo("11");
            assertThat(record.getVolume()).isEqualTo(100L);
            assertThat(record.getTradingAmount()).isNull();
        });
        verify(prices, times(30)).fetchOverseasStockDailyPrices(any(), eq(END));
    }

    @Test
    void pages_back_from_the_oldest_date() {
        List<LocalDate> sessions = sessionsUntil(END);
        int size = sessions.size();

        serviceAt(AFTER_CUTOFF).syncPrices(sessions.get(size - 252), END);

        ArgumentCaptor<LocalDate> baseDates = ArgumentCaptor.forClass(LocalDate.class);
        verify(prices, times(3)).fetchOverseasStockDailyPrices(
                argThat(stock -> stock.getTicker().equals("AAPL")), baseDates.capture());
        assertThat(baseDates.getAllValues())
                .containsExactly(END, sessions.get(size - 100), sessions.get(size - 199));
        assertThat(saved.get("AAPL")).hasSize(252)
                .allSatisfy(record -> assertThat(record.getDataStatus()).isEqualTo("FINAL"));
    }

    @Test
    void different_boundary_values_are_rejected() {
        List<LocalDate> sessions = sessionsUntil(END);
        aapl = baseDate -> baseDate.equals(END) ? page(baseDate)
                : replaceFirst(page(baseDate), row(baseDate, "10", "12", "9", "11.0001", 100L));

        assertThatThrownBy(() -> serviceAt(AFTER_CUTOFF).syncPrices(sessions.get(sessions.size() - 120), END))
                .isInstanceOf(IllegalStateException.class).hasMessageEndingWith("for AAPL");

        assertThat(saved).hasSize(29).doesNotContainKey("AAPL");
    }

    @Test
    void stops_when_the_page_does_not_move_to_the_past() {
        aapl = baseDate -> List.of(row(END, "10", "12", "9", "11", 100L));

        assertThatThrownBy(() -> serviceAt(AFTER_CUTOFF).syncPrices(END, END))
                .isInstanceOf(IllegalStateException.class).hasMessageEndingWith("for AAPL");

        verify(prices).fetchOverseasStockDailyPrices(argThat(stock -> stock.getTicker().equals("AAPL")), any());
        assertThat(saved.get("AAPL")).extracting(EodStockPrice::getDataStatus)
                .containsExactly("INCOMPLETE", "INCOMPLETE", "INCOMPLETE", "INCOMPLETE", "FINAL");
    }

    static Stream<List<KisOverseasStockDailyPrice>> invalidPages() {
        KisOverseasStockDailyPrice valid = row(END, "10", "12", "9", "11", 100L);
        return Stream.of(
                List.of(row(END.plusDays(1), "10", "12", "9", "11", 100L), valid),
                List.of(valid, valid),
                List.of(valid, row(LocalDate.of(2026, 12, 19), "10", "12", "9", "11", 100L)),
                List.of(valid, row(null, "10", "12", "9", "11", 100L)),
                List.of(row(END, "10", "12", "9", "11.00001", 100L)));
    }

    @ParameterizedTest
    @MethodSource("invalidPages")
    void a_page_with_an_invalid_row_is_rejected_for_that_stock_only(List<KisOverseasStockDailyPrice> rows) {
        aapl = baseDate -> rows;

        assertThatThrownBy(() -> serviceAt(AFTER_CUTOFF).syncPrices(END, END))
                .isInstanceOf(IllegalStateException.class).hasMessageEndingWith("for AAPL");

        assertThat(saved).hasSize(29).doesNotContainKey("AAPL");
    }

    @Test
    void missing_values_and_sessions_are_stored_as_incomplete_without_zero_fill() {
        aapl = baseDate -> List.of(
                row(END, "10", "12", "9", "11", 100L),
                row(LocalDate.of(2026, 12, 17), "10", "12", "9", "11", null),
                row(LocalDate.of(2026, 12, 16), "10", "12", "9", "0", 100L),
                row(LocalDate.of(2026, 12, 15), null, "12", "9", "11", 100L));

        assertThatThrownBy(() -> serviceAt(AFTER_CUTOFF).syncPrices(END, END))
                .isInstanceOf(IllegalStateException.class).hasMessageEndingWith("for AAPL");

        List<EodStockPrice> records = saved.get("AAPL");
        assertThat(records).extracting(EodStockPrice::getDataStatus)
                .containsExactly("INCOMPLETE", "INCOMPLETE", "INCOMPLETE", "INCOMPLETE", "FINAL");
        assertThat(records.get(0).getOpenPrice()).isNull();
        assertThat(records.get(1).getClosePrice()).isNull();
        assertThat(records.get(2).getVolume()).isNull();
        assertThat(records.get(3)).satisfies(missing -> {
            assertThat(missing.getId().getTradeDate()).isEqualTo(LocalDate.of(2026, 12, 18));
            assertThat(missing.getClosePrice()).isNull();
            assertThat(missing.getVolume()).isNull();
        });
    }

    @Test
    void every_failed_stock_is_reported_after_the_rest_are_saved() {
        doThrow(new IllegalStateException("KIS unavailable")).when(prices).fetchOverseasStockDailyPrices(
                argThat(stock -> List.of("AAPL", "KO").contains(stock.getTicker())), any());

        assertThatThrownBy(() -> serviceAt(AFTER_CUTOFF).syncPrices(END, END))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("AAPL").hasMessageContaining("KO")
                .satisfies(error -> assertThat(error.getSuppressed()).hasSize(2));

        assertThat(saved).hasSize(28);
    }

    @ParameterizedTest
    @CsvSource({
            "2026-11-27, 2026-11-27T18:14:59Z, PROVISIONAL",
            "2026-11-27, 2026-11-27T18:15:00Z, FINAL",
            "2026-03-06, 2026-03-06T21:14:59Z, PROVISIONAL",
            "2026-03-06, 2026-03-06T21:15:00Z, FINAL",
            "2026-03-09, 2026-03-09T20:14:59Z, PROVISIONAL",
            "2026-03-09, 2026-03-09T20:15:00Z, FINAL",
            "2026-10-30, 2026-10-30T20:14:59Z, PROVISIONAL",
            "2026-10-30, 2026-10-30T20:15:00Z, FINAL",
            "2026-11-02, 2026-11-02T21:14:59Z, PROVISIONAL",
            "2026-11-02, 2026-11-02T21:15:00Z, FINAL"
    })
    void status_follows_the_fifteen_minute_cutoff(LocalDate session, Instant now, String expected) {
        serviceAt(now).syncPrices(session, session);

        for (String ticker : List.of("AAPL", "JPM", "SPY")) {
            assertThat(saved.get(ticker)).hasSize(5);
            assertThat(saved.get(ticker).getLast().getId().getTradeDate()).isEqualTo(session);
            assertThat(saved.get(ticker).getLast().getDataStatus()).isEqualTo(expected);
            assertThat(saved.get(ticker).getFirst().getDataStatus()).isEqualTo("FINAL");
        }
    }

    @ParameterizedTest
    @CsvSource({
            "2026-11-27, 2026-11-27T17:59:59Z",
            "2026-03-06, 2026-03-06T20:59:59Z",
            "2026-03-09, 2026-03-09T19:59:59Z",
            "2026-11-02, 2026-11-02T20:59:59Z"
    })
    void an_unfinished_session_is_rejected_before_any_call(LocalDate session, Instant now) {
        assertThatThrownBy(() -> serviceAt(now).syncPrices(session, session))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("not completed");

        verifyNoInteractions(prices, stocks, eod);
    }

    @Test
    void an_invalid_range_is_rejected() {
        assertThatThrownBy(() -> serviceAt(AFTER_CUTOFF).syncPrices(END, END.minusDays(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> serviceAt(AFTER_CUTOFF).syncPrices(null, END))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private void given(Stock existing) {
        lenient().when(stocks.loadStocksByTickers(anyList())).thenReturn(List.of(existing));
    }

    private UsStockEodSyncService serviceAt(Instant now) {
        return new UsStockEodSyncService(prices, stocks, eod, CALENDAR, Clock.fixed(now, ZoneOffset.UTC));
    }

    private static Stock stock(String ticker, MarketType market) {
        return Stock.of(ticker, null, ticker, market, Currency.USD, null, StockStatus.ACTIVE);
    }

    private static List<LocalDate> sessionsUntil(LocalDate baseDate) {
        return CALENDAR.calendarDays("NYSE", LocalDate.of(2025, 1, 1), baseDate).stream()
                .filter(TradingCalendar::isTradingDay).map(TradingCalendar::getTradeDate).toList();
    }

    /** 실제 KIS처럼 기준일을 포함해 최신순 100거래일을 돌려준다. */
    private static List<KisOverseasStockDailyPrice> page(LocalDate baseDate) {
        return sessionsUntil(baseDate).reversed().stream().limit(100)
                .map(date -> row(date, "10", "12", "9", "11", 100L)).toList();
    }

    private static List<KisOverseasStockDailyPrice> replaceFirst(List<KisOverseasStockDailyPrice> rows,
            KisOverseasStockDailyPrice first) {
        List<KisOverseasStockDailyPrice> changed = new ArrayList<>(rows);
        changed.set(0, first);
        return changed;
    }

    private static KisOverseasStockDailyPrice row(LocalDate date, String open, String high, String low, String close,
            Long volume) {
        BigDecimal[] values = Arrays.stream(new String[] {open, high, low, close})
                .map(value -> value == null ? null : new BigDecimal(value)).toArray(BigDecimal[]::new);
        return new KisOverseasStockDailyPrice(date, values[0], values[1], values[2], values[3], volume);
    }
}
