package org.stockwellness.application.service.batch;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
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

/** 미국 대표 종목의 일별 원주가를 수집한다. 거래대금과 수정주가는 저장하지 않는다. */
@Slf4j
@Service
public class UsStockEodSyncService {
    private static final String TARGETS_PATH = "market-data/us-stocks.csv";
    private static final String TARGETS_HEADER = "ticker,market,name";
    private static final String SOURCE = "KIS:HHDFS76240000:RAW";
    private static final String QUOTE_SCOPE = "REGULAR";
    private static final int MAX_ROWS = 100;
    /** 뒤늦은 정정과 전날 누락을 보정하기 위해 항상 다시 확인하는 거래일 수. 호출 수는 늘지 않는다. */
    private static final int RECHECK_SESSIONS = 5;
    /** 종목 시장별 거래일 달력. KIS는 NYSE Arca ETF를 AMEX로 분류하므로 NYSE 달력을 쓴다. */
    private static final Map<String, String> CALENDAR_BY_MARKET =
            Map.of("NASDAQ", "NASDAQ", "NYSE", "NYSE", "AMEX", "NYSE");

    private final KisDailyPricePort kisDailyPricePort;
    private final StockPort stockPort;
    private final EodStockPricePort eodStockPricePort;
    private final UsMarketCalendar usMarketCalendar;
    private final Clock clock;

    @Autowired
    UsStockEodSyncService(KisDailyPricePort kisDailyPricePort, StockPort stockPort,
            EodStockPricePort eodStockPricePort, UsMarketCalendar usMarketCalendar,
            ObjectProvider<Clock> clockProvider) {
        this(kisDailyPricePort, stockPort, eodStockPricePort, usMarketCalendar,
                clockProvider.getIfAvailable(Clock::systemUTC));
    }

    UsStockEodSyncService(KisDailyPricePort kisDailyPricePort, StockPort stockPort,
            EodStockPricePort eodStockPricePort, UsMarketCalendar usMarketCalendar, Clock clock) {
        this.kisDailyPricePort = kisDailyPricePort;
        this.stockPort = stockPort;
        this.eodStockPricePort = eodStockPricePort;
        this.usMarketCalendar = usMarketCalendar;
        this.clock = clock;
    }

    /** 배치 step 트랜잭션에 묶이면 한 종목의 실패가 저장된 종목까지 롤백하므로 종목마다 따로 커밋한다. */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void syncPrices(LocalDate startDate, LocalDate endDate) {
        if (startDate == null || endDate == null || startDate.isAfter(endDate)) {
            throw new IllegalArgumentException("A valid US stock EOD date range is required");
        }
        Instant now = clock.instant();
        Map<String, List<TradingCalendar>> sessionsByCalendar = new HashMap<>();
        for (String calendar : Set.copyOf(CALENDAR_BY_MARKET.values())) {
            sessionsByCalendar.put(calendar, completedSessions(calendar, startDate, endDate, now));
        }

        List<UsStock> targets = loadTargets();
        Map<String, Stock> stocks = registerMissing(targets);
        Map<String, RuntimeException> failures = new LinkedHashMap<>();
        for (UsStock target : targets) {
            try {
                Stock stock = stocks.get(target.ticker());
                if (stock == null) {
                    throw new IllegalStateException("Ticker is already registered in another market: " + target.ticker());
                }
                syncStock(stock, sessionsByCalendar.get(CALENDAR_BY_MARKET.get(target.market().name())), now);
            } catch (RuntimeException exception) {
                log.error("US stock EOD sync failed: ticker={}", target.ticker(), exception);
                failures.put(target.ticker(), exception);
            }
        }
        if (!failures.isEmpty()) {
            IllegalStateException failure = new IllegalStateException(
                    "US stock EOD sync failed for " + String.join(", ", failures.keySet()));
            failures.values().forEach(failure::addSuppressed);
            throw failure;
        }
    }

    private List<TradingCalendar> completedSessions(String calendar, LocalDate startDate, LocalDate endDate, Instant now) {
        LocalDate recheckStart = usMarketCalendar.latestTradingDayOnOrBefore(calendar, endDate).getTradeDate();
        for (int i = 1; i < RECHECK_SESSIONS; i++) {
            recheckStart = usMarketCalendar.latestTradingDayOnOrBefore(calendar, recheckStart.minusDays(1)).getTradeDate();
        }
        LocalDate start = recheckStart.isBefore(startDate) ? recheckStart : startDate;
        List<TradingCalendar> sessions = usMarketCalendar.calendarDays(calendar, start, endDate).stream()
                .filter(TradingCalendar::isTradingDay).toList();
        if (!sessions.stream().allMatch(session -> NewMarketDataSyncService.isEodSessionComplete(session, now))) {
            throw new IllegalStateException("US stock EOD session is not completed in " + start + ".." + endDate);
        }
        return sessions;
    }

    private Map<String, Stock> registerMissing(List<UsStock> targets) {
        Map<String, List<Stock>> existing = stockPort
                .loadStocksByTickers(targets.stream().map(UsStock::ticker).toList()).stream()
                .collect(Collectors.groupingBy(Stock::getTicker));
        Map<String, Stock> stocks = new HashMap<>();
        List<Stock> missing = new ArrayList<>();
        for (UsStock target : targets) {
            List<Stock> matches = existing.getOrDefault(target.ticker(), List.of());
            if (matches.isEmpty()) {
                Stock created = Stock.of(target.ticker(), null, target.name(), target.market(), Currency.USD, null,
                        StockStatus.ACTIVE);
                missing.add(created);
                stocks.put(target.ticker(), created);
            } else if (matches.stream().allMatch(stock -> stock.getMarketType() == target.market())) {
                stocks.put(target.ticker(), matches.getFirst());
            }
        }
        if (!missing.isEmpty()) stockPort.saveAll(missing);
        return stocks;
    }

    private void syncStock(Stock stock, List<TradingCalendar> sessions, Instant now) {
        Map<LocalDate, Quote> quotes = fetchQuotes(stock, sessions);
        List<EodStockPrice> records = sessions.stream()
                .map(session -> toRecord(stock, session, quotes.getOrDefault(session.getTradeDate(), Quote.MISSING), now))
                .toList();
        eodStockPricePort.upsertObservations(records, List.of());
        List<LocalDate> incomplete = records.stream()
                .filter(record -> "INCOMPLETE".equals(record.getDataStatus()))
                .map(record -> record.getId().getTradeDate()).toList();
        if (!incomplete.isEmpty()) {
            throw new IllegalStateException("KIS returned incomplete US stock prices for " + stock.getTicker()
                    + " on " + incomplete);
        }
    }

    private Map<LocalDate, Quote> fetchQuotes(Stock stock, List<TradingCalendar> sessions) {
        Set<LocalDate> openDates = sessions.stream().map(TradingCalendar::getTradeDate).collect(Collectors.toSet());
        LocalDate start = sessions.getFirst().getTradeDate();
        LocalDate baseDate = sessions.getLast().getTradeDate();
        Map<LocalDate, Quote> quotes = new HashMap<>();
        while (true) {
            List<KisOverseasStockDailyPrice> rows = kisDailyPricePort.fetchOverseasStockDailyPrices(stock, baseDate);
            if (rows == null || rows.size() > MAX_ROWS) {
                throw new IllegalArgumentException("Invalid KIS US stock price response size");
            }
            Set<LocalDate> pageDates = new HashSet<>();
            LocalDate oldest = baseDate;
            for (KisOverseasStockDailyPrice row : rows) {
                LocalDate date = row == null ? null : row.baseDate();
                if (date == null || date.isAfter(baseDate) || !pageDates.add(date)
                        || (!date.isBefore(start) && !openDates.contains(date))) {
                    throw new IllegalArgumentException("KIS US stock price response contains an invalid or duplicate date: " + date);
                }
                if (date.isBefore(oldest)) oldest = date;
                // KIS는 요청 구간과 관계없이 100거래일을 돌려주므로 시작일 이전 행은 정상이다.
                if (date.isBefore(start)) continue;
                Quote quote = Quote.from(row);
                Quote previous = quotes.putIfAbsent(date, quote);
                if (previous != null && !previous.equals(quote)) {
                    throw new IllegalArgumentException("KIS US stock price pages disagree on " + date);
                }
            }
            if (!oldest.isAfter(start) || oldest.equals(baseDate)) return quotes;
            baseDate = oldest;
        }
    }

    private static EodStockPrice toRecord(Stock stock, TradingCalendar session, Quote quote, Instant now) {
        String status = !quote.isComplete() ? "INCOMPLETE"
                : NewMarketDataSyncService.isOperationalEodCutoffReached(session.getClosesAt().toInstant(), now)
                        ? "FINAL" : "PROVISIONAL";
        return EodStockPrice.of(stock, session.getTradeDate(), QUOTE_SCOPE, quote.open(), quote.high(), quote.low(),
                quote.close(), quote.volume(), null, SOURCE, status);
    }

    static List<UsStock> loadTargets() {
        try {
            return parseTargets(new ClassPathResource(TARGETS_PATH)
                    .getContentAsString(StandardCharsets.UTF_8).lines().toList());
        } catch (IOException exception) {
            throw new UncheckedIOException("Failed to read " + TARGETS_PATH, exception);
        }
    }

    static List<UsStock> parseTargets(List<String> lines) {
        if (lines.isEmpty() || !TARGETS_HEADER.equals(lines.getFirst())) {
            throw new IllegalStateException("US stock target file must start with " + TARGETS_HEADER);
        }
        List<UsStock> targets = new ArrayList<>();
        Set<String> tickers = new HashSet<>();
        for (String line : lines.subList(1, lines.size())) {
            String[] fields = line.split(",", 3);
            // Stock.of는 기호를 지우고 저장하므로 BRK.B 같은 티커는 여기서 막는다.
            if (fields.length != 3 || !fields[0].matches("[0-9A-Z]{1,20}")
                    || !CALENDAR_BY_MARKET.containsKey(fields[1]) || fields[2].isBlank() || !tickers.add(fields[0])) {
                throw new IllegalStateException("Invalid US stock target: " + line);
            }
            targets.add(new UsStock(fields[0], MarketType.valueOf(fields[1]), fields[2].trim()));
        }
        return List.copyOf(targets);
    }

    record UsStock(String ticker, MarketType market, String name) {}

    private record Quote(BigDecimal open, BigDecimal high, BigDecimal low, BigDecimal close, Long volume) {
        private static final Quote MISSING = new Quote(null, null, null, null, null);

        static Quote from(KisOverseasStockDailyPrice row) {
            return new Quote(price(row.openPrice()), price(row.highPrice()), price(row.lowPrice()),
                    price(row.closePrice()), row.volume());
        }

        boolean isComplete() {
            return open != null && high != null && low != null && close != null && volume != null;
        }

        /** 0 이하는 값이 없는 것으로 본다. 소수 4자리를 넘으면 반올림하지 않고 실패시킨다. */
        private static BigDecimal price(BigDecimal value) {
            return value == null || value.signum() <= 0 ? null : value.setScale(4, RoundingMode.UNNECESSARY);
        }
    }
}
