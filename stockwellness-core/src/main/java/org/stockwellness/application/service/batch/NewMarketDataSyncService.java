package org.stockwellness.application.service.batch;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.stockwellness.adapter.out.external.kis.dto.BenchmarkPriceData;
import org.stockwellness.adapter.out.external.kis.dto.KisDailyPriceDetail;
import org.stockwellness.adapter.out.external.kis.dto.KisDailySectorDetail;
import org.stockwellness.adapter.out.external.kis.dto.KisHolidayEntry;
import org.stockwellness.adapter.out.external.kis.dto.KisInvestorTradeByStockDaily;
import org.stockwellness.application.port.in.batch.NewMarketDataSyncUseCase;
import org.stockwellness.application.port.out.external.kis.KisDailyPricePort;
import org.stockwellness.application.port.out.external.kis.KisIndexPricePort;
import org.stockwellness.application.port.out.external.kis.KisHolidayPort;
import org.stockwellness.application.port.out.stock.EodStockPricePort;
import org.stockwellness.application.port.out.stock.EodStockInvestorTradePort;
import org.stockwellness.application.port.out.stock.IndexDailyPort;
import org.stockwellness.application.port.out.stock.TradingCalendarPort;
import org.stockwellness.domain.stock.Stock;
import org.stockwellness.domain.stock.StockStatus;
import org.stockwellness.domain.stock.TradingCalendar;
import org.stockwellness.domain.stock.insight.BenchmarkDataStatus;
import org.stockwellness.domain.stock.insight.IndexDaily;
import org.stockwellness.domain.stock.insight.IndexSeries;
import org.stockwellness.domain.stock.price.EodStockPrice;
import org.stockwellness.domain.stock.price.StockPriceAdjustment;
import org.stockwellness.domain.stock.price.InvestorSourceType;
import org.stockwellness.domain.stock.price.EodStockInvestorTradeDaily;

@Slf4j
@Service
public class NewMarketDataSyncService implements NewMarketDataSyncUseCase {
    static final Duration OPERATIONAL_EOD_CUTOFF_BUFFER = Duration.ofMinutes(15);
    private static final int FIRST_VERIFIED_KRX_YEAR = 2025;
    private static final int LAST_VERIFIED_KRX_YEAR = 2027;
    private static final String STOCK_API = "FHKST03010100";
    private static final String INDEX_API = "FHKUP03500100";
    private static final String OVERSEAS_INDEX_API = "FHKST03030100";
    private static final int STOCK_MAX_ROWS = 100;
    private static final int INDEX_MAX_ROWS = 50;
    // KIS FHKST03030100 silently truncates leading rows above ~32 trading rows in 47-50 calendar-day windows;
    // a 30-calendar-day window caps open sessions at <=22.
    private static final int OVERSEAS_INDEX_MAX_ROWS = 30;
    private static final int INVESTOR_MAX_ROWS = 30;
    private static final int PRICE_PRECISION = 19;
    private static final int AMOUNT_PRECISION = 25;
    private static final ZoneId KOREA_ZONE = ZoneId.of("Asia/Seoul");
    private static final LocalTime KRX_REGULAR_OPEN = LocalTime.of(9, 0);
    private static final LocalTime KRX_REGULAR_CLOSE = LocalTime.of(15, 30);
    private static final Map<LocalDate, KrxSessionHours> KRX_SESSION_OVERRIDES = Map.of(
            LocalDate.of(2025, 1, 2), new KrxSessionHours(LocalTime.of(10, 0), KRX_REGULAR_CLOSE),
            LocalDate.of(2026, 1, 2), new KrxSessionHours(LocalTime.of(10, 0), KRX_REGULAR_CLOSE),
            LocalDate.of(2027, 1, 4), new KrxSessionHours(LocalTime.of(10, 0), KRX_REGULAR_CLOSE),
            LocalDate.of(2025, 11, 13), new KrxSessionHours(LocalTime.of(10, 0), LocalTime.of(16, 30)),
            LocalDate.of(2026, 11, 19), new KrxSessionHours(LocalTime.of(10, 0), LocalTime.of(16, 30)));
    // 2028학년도 수능일. KRX가 거래시간을 공지하면 KRX_SESSION_OVERRIDES로 옮긴다.
    private static final Set<LocalDate> KRX_HOURS_PENDING_DATES = Set.of(LocalDate.of(2027, 11, 18));
    private static final String INVESTOR_API = "FHPTJ04160001";
    private static final BigDecimal KIS_INVESTOR_AMOUNT_UNIT = new BigDecimal("1000000");
    private static final List<InvestorSourceType> INVESTOR_TYPES = List.of(InvestorSourceType.values());

    private final KisDailyPricePort kisDailyPricePort;
    private final KisIndexPricePort kisIndexPricePort;
    private final KisHolidayPort kisHolidayPort;
    private final EodStockPricePort eodStockPricePort;
    private final EodStockInvestorTradePort eodStockInvestorTradePort;
    private final IndexDailyPort indexDailyPort;
    private final TradingCalendarPort tradingCalendarPort;
    private final Clock clock;

    public NewMarketDataSyncService(
            KisDailyPricePort kisDailyPricePort,
            KisIndexPricePort kisIndexPricePort,
            KisHolidayPort kisHolidayPort,
            EodStockPricePort eodStockPricePort,
            EodStockInvestorTradePort eodStockInvestorTradePort,
            IndexDailyPort indexDailyPort,
            TradingCalendarPort tradingCalendarPort) {
        this(kisDailyPricePort, kisIndexPricePort, kisHolidayPort, eodStockPricePort,
                eodStockInvestorTradePort, indexDailyPort, tradingCalendarPort, Clock.systemUTC());
    }

    @Autowired
    NewMarketDataSyncService(
            KisDailyPricePort kisDailyPricePort,
            KisIndexPricePort kisIndexPricePort,
            KisHolidayPort kisHolidayPort,
            EodStockPricePort eodStockPricePort,
            EodStockInvestorTradePort eodStockInvestorTradePort,
            IndexDailyPort indexDailyPort,
            TradingCalendarPort tradingCalendarPort,
            ObjectProvider<Clock> clockProvider) {
        this(kisDailyPricePort, kisIndexPricePort, kisHolidayPort, eodStockPricePort,
                eodStockInvestorTradePort, indexDailyPort, tradingCalendarPort,
                clockProvider.getIfAvailable(Clock::systemUTC));
    }

    NewMarketDataSyncService(
            KisDailyPricePort kisDailyPricePort,
            KisIndexPricePort kisIndexPricePort,
            KisHolidayPort kisHolidayPort,
            EodStockPricePort eodStockPricePort,
            EodStockInvestorTradePort eodStockInvestorTradePort,
            IndexDailyPort indexDailyPort,
            TradingCalendarPort tradingCalendarPort,
            Clock clock) {
        this.kisDailyPricePort = kisDailyPricePort;
        this.kisIndexPricePort = kisIndexPricePort;
        this.kisHolidayPort = kisHolidayPort;
        this.eodStockPricePort = eodStockPricePort;
        this.eodStockInvestorTradePort = eodStockInvestorTradePort;
        this.indexDailyPort = indexDailyPort;
        this.tradingCalendarPort = tradingCalendarPort;
        this.clock = Objects.requireNonNull(clock, "clock is required");
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void syncTradingCalendar(LocalDate baseDate) {
        if (baseDate == null) throw new IllegalArgumentException("KIS holiday base date is required");
        List<KisHolidayEntry> response = kisHolidayPort.fetchHolidays(baseDate);
        if (response == null || response.isEmpty()) throw new IllegalStateException("KIS returned no calendar rows");
        Set<LocalDate> dates = new HashSet<>();
        List<TradingCalendar> records = new ArrayList<>();
        for (KisHolidayEntry row : response) {
            LocalDate date = row == null ? null : parseDate(row.baseDate());
            if (date == null || !dates.add(date)
                    || !("Y".equals(row.marketOpen()) || "N".equals(row.marketOpen()))) {
                throw new IllegalArgumentException("KIS calendar response contains an invalid or duplicate row");
            }
            boolean open = "Y".equals(row.marketOpen());
            if (awaitsKrxNotice(date) && !date.equals(baseDate)) {
                if (KRX_HOURS_PENDING_DATES.contains(date)) {
                    log.warn("KRX session hours are not verified yet; skipping calendar date {}", date);
                }
                continue;
            }
            if (open && (date.getYear() < FIRST_VERIFIED_KRX_YEAR || awaitsKrxNotice(date))) {
                throw new IllegalStateException("No verified KRX session hours for open date " + date);
            }
            KrxSessionHours hours = KRX_SESSION_OVERRIDES.getOrDefault(date,
                    new KrxSessionHours(KRX_REGULAR_OPEN, KRX_REGULAR_CLOSE));
            var opensAt = open ? date.atTime(hours.open()).atZone(KOREA_ZONE).toOffsetDateTime() : null;
            var closesAt = open ? date.atTime(hours.close()).atZone(KOREA_ZONE).toOffsetDateTime() : null;
            String sessionSource = KRX_SESSION_OVERRIDES.containsKey(date)
                    ? "KRX:OFFICIAL_OVERRIDE" : "KRX:REGULAR";
            records.add(TradingCalendar.of("KOSPI", date, open, opensAt, closesAt,
                    "KIS:CTCA0903R|" + sessionSource));
            records.add(TradingCalendar.of("KOSDAQ", date, open, opensAt, closesAt,
                    "KIS:CTCA0903R|" + sessionSource));
        }
        if (!dates.contains(baseDate)) throw new IllegalArgumentException("KIS calendar response omitted the requested base date");
        tradingCalendarPort.upsert(records);
    }

    private static boolean awaitsKrxNotice(LocalDate date) {
        return date.getYear() > LAST_VERIFIED_KRX_YEAR || KRX_HOURS_PENDING_DATES.contains(date);
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void syncStockPrices(Stock stock, LocalDate startDate, LocalDate endDate) {
        validateRange(stock, startDate, endDate);
        requireCollectibleKrxStock(stock, "stock price");
        Instant now = clock.instant();
        ensureEndDateNotFuture(stock.getMarketCode(), endDate, now);
        CompletedOpenSessions completed = completedListedOpenDates(stock, startDate, endDate, now,
                "No completed KIS stock price EOD session in requested range");
        List<LocalDate> openDates = completed.dates();
        LocalDate adjustmentAsOf = LocalDate.ofInstant(now, marketZone(stock.getMarketCode()));
        boolean incomplete = false;
        for (List<LocalDate> chunk : calendarWindows(openDates, startDate, endDate, STOCK_MAX_ROWS)) {
            LocalDate from = chunk.getFirst();
            LocalDate to = chunk.getLast();
            Set<LocalDate> requestedDates = Set.copyOf(chunk);
            List<KisDailyPriceDetail> rows = kisDailyPricePort.fetchDailyPrices(stock, from, to);
            if (rows == null || rows.size() > STOCK_MAX_ROWS) throw new IllegalArgumentException("Invalid KIS price response size");
            List<EodStockPrice> records = new ArrayList<>();
            Set<LocalDate> seen = new HashSet<>();
            for (KisDailyPriceDetail row : rows) {
                LocalDate date = row == null ? null : row.baseDate();
                if (date == null || !requestedDates.contains(date) || !seen.add(date)) {
                    throw new IllegalArgumentException("KIS price response contains an invalid or duplicate date");
                }
                boolean complete = present(row.openPrice()) && present(row.highPrice()) && present(row.lowPrice())
                        && present(row.closePrice()) && row.volume() != null && present(row.transactionAmt())
                        && ("Y".equals(row.modYn()) || "N".equals(row.modYn()));
                String status = resolveDataStatus(complete, completed.closesAt(date), now);
                NormalizedOhlc ohlc = normalizeZeroVolumeQuote(
                        price(row.openPrice()), price(row.highPrice()),
                        price(row.lowPrice()), price(row.closePrice()), row.volume());
                records.add(EodStockPrice.of(stock, date, "KRX", ohlc.open(), ohlc.high(),
                        ohlc.low(), ohlc.close(), row.volume(), amount(row.transactionAmt()),
                        "KIS:" + STOCK_API + ":RAW", status));
            }
            for (LocalDate missing : chunk) {
                if (seen.add(missing)) records.add(EodStockPrice.of(stock, missing, "KRX", null, null, null,
                        null, null, null, "KIS:" + STOCK_API + ":RAW", "INCOMPLETE"));
            }
            List<StockPriceAdjustment> adjustments = adjustedPrices(stock, from, to, requestedDates, adjustmentAsOf);
            eodStockPricePort.upsertObservations(records, adjustments);
            incomplete |= records.stream().anyMatch(record -> "INCOMPLETE".equals(record.getDataStatus()));
        }
        if (incomplete) {
            throw new IllegalStateException("KIS stock price source returned incomplete observations for "
                    + stock.getTicker() + " in " + startDate + ".." + endDate);
        }
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void syncStockInvestorTrades(Stock stock, LocalDate startDate, LocalDate endDate) {
        validateRange(stock, startDate, endDate);
        requireCollectibleKrxStock(stock, "investor");
        Instant now = clock.instant();
        ensureEndDateNotFuture(stock.getMarketCode(), endDate, now);
        CompletedOpenSessions completed = completedListedOpenDates(stock, startDate, endDate, now,
                "No completed KIS investor EOD session in requested range");
        List<LocalDate> openDates = completed.dates();
        boolean incomplete = false;
        for (int offset = 0; offset < openDates.size(); offset += INVESTOR_MAX_ROWS) {
            List<LocalDate> chunk = List.copyOf(openDates.subList(offset,
                    Math.min(offset + INVESTOR_MAX_ROWS, openDates.size())));
            LocalDate firstDate = chunk.getFirst();
            LocalDate lastDate = chunk.getLast();
            Set<LocalDate> requestedDates = Set.copyOf(chunk);
            List<KisInvestorTradeByStockDaily> response =
                    kisDailyPricePort.fetchInvestorTradeByStockDaily(stock, lastDate);
            if (response == null || response.size() > INVESTOR_MAX_ROWS) {
                throw new IllegalArgumentException("Invalid KIS investor response size");
            }
            Map<LocalDate, KisInvestorTradeByStockDaily> observations = new HashMap<>();
            for (KisInvestorTradeByStockDaily row : response) {
                LocalDate date = row == null ? null : parseDate(row.baseDate());
                if (date == null || date.isAfter(lastDate) || observations.containsKey(date)) {
                    throw new IllegalArgumentException("KIS investor response contains an invalid or duplicate date");
                }
                // KIS may return older history beyond a short final chunk's requested sessions.
                if (!date.isBefore(firstDate) && !requestedDates.contains(date)) {
                    throw new IllegalArgumentException(
                            "KIS investor response contains an unexpected date in the requested window");
                }
                observations.put(date, row);
            }

            List<EodStockInvestorTradeDaily> records = new ArrayList<>(chunk.size() * INVESTOR_TYPES.size());
            for (LocalDate tradeDate : chunk) {
                Instant closesAt = completed.closesAt(tradeDate);
                Map<InvestorSourceType, InvestorFlows> flows = investorFlows(observations.get(tradeDate));
                for (InvestorSourceType type : INVESTOR_TYPES) {
                    InvestorFlows flow = flows.get(type);
                    BigDecimal quantity = flow == null ? null : investorQuantity(flow.quantity());
                    BigDecimal netAmount = flow == null ? null : investorAmount(flow.amount());
                    String status = resolveDataStatus(quantity != null && netAmount != null, closesAt, now);
                    records.add(new EodStockInvestorTradeDaily(stock.getId(), tradeDate, "KRX", type, quantity,
                            netAmount, status, "KIS:" + INVESTOR_API + ":J", now));
                }
            }
            incomplete |= records.stream().anyMatch(row -> "INCOMPLETE".equals(row.dataStatus()));
            eodStockInvestorTradePort.upsert(records);
        }
        if (incomplete) {
            throw new IllegalStateException("KIS investor source returned incomplete observations for "
                    + stock.getTicker() + " in " + startDate + ".." + endDate);
        }
    }

    private List<StockPriceAdjustment> adjustedPrices(Stock stock, LocalDate from, LocalDate to,
            Set<LocalDate> requestedDates, LocalDate adjustmentAsOf) {
        List<KisDailyPriceDetail> rows = kisDailyPricePort.fetchAdjustedDailyPrices(stock, from, to);
        if (rows == null || rows.size() > STOCK_MAX_ROWS) {
            throw new IllegalArgumentException("Invalid KIS adjusted price response size");
        }
        Set<LocalDate> seen = new HashSet<>();
        List<StockPriceAdjustment> adjustments = new ArrayList<>();
        for (KisDailyPriceDetail row : rows) {
            LocalDate date = row == null ? null : row.baseDate();
            if (date == null || !requestedDates.contains(date) || !seen.add(date)) {
                throw new IllegalArgumentException("KIS adjusted price response contains an invalid or duplicate date");
            }
            if (row.closePrice() == null) continue;
            NormalizedOhlc ohlc = normalizeZeroVolumeQuote(
                    price(row.openPrice()), price(row.highPrice()),
                    price(row.lowPrice()), price(row.closePrice()), row.volume());
            adjustments.add(StockPriceAdjustment.of(stock, date, "KRX", adjustmentAsOf,
                    ohlc.open(), ohlc.high(), ohlc.low(), ohlc.close(),
                    "KIS:" + STOCK_API + ":ADJUSTED"));
        }
        return adjustments;
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void syncIndexPrices(IndexSeries series, LocalDate startDate, LocalDate endDate) {
        validateRange(series, startDate, endDate);
        requireSupportedIndexSeries(series);
        Instant now = clock.instant();
        ensureEndDateNotFuture(series.getCalendarMarketCode(), endDate, now);
        if ("kis.ovrs.idxcode.N".equals(series.getProviderNamespace())) {
            upsertOverseasIndexPrices(series, startDate, endDate, now);
            return;
        }
        upsertDomesticIndexPrices(series, startDate, endDate, now);
    }

    private void upsertDomesticIndexPrices(IndexSeries series, LocalDate startDate, LocalDate endDate, Instant now) {
        String marketCode = series.getCalendarMarketCode();
        CompletedOpenSessions completed = completedOpenDates(marketCode, startDate, endDate, now,
                "No completed KIS index EOD session in requested range");
        List<LocalDate> completedDates = completed.dates();
        List<IndexDaily> records = new ArrayList<>();
        for (List<LocalDate> chunk : calendarWindows(completedDates, startDate, endDate, INDEX_MAX_ROWS)) {
            LocalDate from = chunk.getFirst();
            LocalDate to = chunk.getLast();
            Set<LocalDate> requestedDates = Set.copyOf(chunk);
            List<KisDailySectorDetail> rows = kisIndexPricePort.fetchRawIndexDailyPrices(series.getProviderSeriesCode(), from, to);
            if (rows == null || rows.size() > INDEX_MAX_ROWS) throw new IllegalArgumentException("Invalid KIS index response size");
            Set<LocalDate> seen = new HashSet<>();
            for (KisDailySectorDetail row : rows) {
                LocalDate date = row == null ? null : parseDate(row.stckBsopDate());
                if (date == null || !requestedDates.contains(date) || !seen.add(date)) {
                    throw new IllegalArgumentException("KIS index response contains an invalid or duplicate date");
                }
                BigDecimal open = decimal(row.sectorIndexOpenPrice());
                BigDecimal high = decimal(row.sectorIndexHighPrice());
                BigDecimal low = decimal(row.sectorIndexLowPrice());
                BigDecimal close = decimal(row.sectorIndexPrice());
                Long volume = integer(row.accumulatedVolume());
                BigDecimal tradingAmount = amount(decimal(row.accumulatedTradingValue()));
                boolean complete = open != null && high != null && low != null && close != null
                        && volume != null && tradingAmount != null;
                BenchmarkDataStatus status = resolveBenchmarkDataStatus(complete, completed.closesAt(date), now);
                records.add(IndexDaily.of(series, date, price(open), price(high), price(low), price(close), volume,
                        tradingAmount, null, null, null, null, null, null, null, INDEX_API, null, status, null));
            }
            for (LocalDate missing : chunk) {
                if (seen.add(missing)) records.add(IndexDaily.of(series, missing, null, null, null, null,
                        null, null, null, null, null, null, null, null, null, INDEX_API, null,
                        BenchmarkDataStatus.INCOMPLETE, null));
            }
        }
        if (!records.isEmpty()) indexDailyPort.upsert(records);
        if (records.stream().anyMatch(record -> record.getPriceStatus() == BenchmarkDataStatus.INCOMPLETE)) {
            throw new IllegalStateException("KIS index price source returned incomplete observations for "
                    + series.getProviderSeriesCode() + " in " + startDate + ".." + endDate);
        }
    }

    private void upsertOverseasIndexPrices(IndexSeries series, LocalDate startDate, LocalDate endDate, Instant now) {
        String marketCode = series.getCalendarMarketCode();
        CompletedOpenSessions completed = completedOpenDates(marketCode, startDate, endDate, now,
                "No completed KIS overseas index EOD session in requested range");
        List<LocalDate> completedDates = completed.dates();
        List<IndexDaily> records = new ArrayList<>();
        for (List<LocalDate> chunk : calendarWindows(completedDates, startDate, endDate, OVERSEAS_INDEX_MAX_ROWS)) {
            LocalDate from = chunk.getFirst();
            LocalDate to = chunk.getLast();
            Set<LocalDate> requestedDates = Set.copyOf(chunk);
            List<BenchmarkPriceData> rows =
                    kisIndexPricePort.fetchOverseasIndexDailyPrices(series.getProviderSeriesCode(), from, to);
            if (rows == null || rows.size() > OVERSEAS_INDEX_MAX_ROWS) {
                throw new IllegalArgumentException("Invalid KIS overseas index response size");
            }
            Set<LocalDate> seen = new HashSet<>();
            for (var row : rows) {
                LocalDate date = row == null ? null : row.baseDate();
                if (date == null || !requestedDates.contains(date) || !seen.add(date)) {
                    throw new IllegalArgumentException("KIS overseas index response contains an invalid or duplicate date");
                }
                BigDecimal open = row.openPrice();
                BigDecimal high = row.highPrice();
                BigDecimal low = row.lowPrice();
                BigDecimal close = row.closePrice();
                Long volume = row.volume();
                boolean complete = open != null && high != null && low != null && close != null && volume != null;
                BenchmarkDataStatus status = resolveBenchmarkDataStatus(complete, completed.closesAt(date), now);
                records.add(IndexDaily.of(series, date, price(open), price(high), price(low), price(close), volume,
                        null, null, null, null, null, null, null, null, OVERSEAS_INDEX_API, null, status, null));
            }
            for (LocalDate missing : chunk) {
                if (seen.add(missing)) records.add(IndexDaily.of(series, missing, null, null, null, null,
                        null, null, null, null, null, null, null, null, null, OVERSEAS_INDEX_API, null,
                        BenchmarkDataStatus.INCOMPLETE, null));
            }
        }
        if (!records.isEmpty()) indexDailyPort.upsert(records);
        if (records.stream().anyMatch(record -> record.getPriceStatus() == BenchmarkDataStatus.INCOMPLETE)) {
            throw new IllegalStateException("KIS overseas index price source returned incomplete observations for "
                    + series.getProviderSeriesCode() + " in " + startDate + ".." + endDate);
        }
    }

    private static void requireSupportedIndexSeries(IndexSeries series) {
        if (!"KIS".equals(series.getProvider()) || !series.isActive() || !series.isCanonical()
                || !"PRICE".equals(series.getReturnBasis()) || !"NONE".equals(series.getDividendBasis())) {
            throw new IllegalArgumentException("Only active canonical KIS price index series are supported");
        }
        boolean domestic = ("KOSPI".equals(series.getCalendarMarketCode())
                || "KOSDAQ".equals(series.getCalendarMarketCode()))
                && "KRW".equals(series.getCurrency())
                && ("kis.idxcode.KOSPI".equals(series.getProviderNamespace())
                    || "kis.idxcode.KOSDAQ".equals(series.getProviderNamespace()))
                && series.getProviderNamespace().endsWith(series.getCalendarMarketCode());
        String code = series.getProviderSeriesCode();
        boolean supportedUsCode = Set.of("SPX", "NDX", ".DJI").contains(code);
        boolean usMarketMatchesCode = "NDX".equals(code)
                ? "NASDAQ".equals(series.getCalendarMarketCode())
                : ("SPX".equals(code) || ".DJI".equals(code)) && "NYSE".equals(series.getCalendarMarketCode());
        boolean us = "kis.ovrs.idxcode.N".equals(series.getProviderNamespace()) && supportedUsCode
                && usMarketMatchesCode && "USD".equals(series.getCurrency());
        if (!domestic && !us) {
            throw new IllegalArgumentException("Only configured KIS domestic series and KIS-supported US indices are supported");
        }
    }

    private static void requireCollectibleKrxStock(Stock stock, String collectionType) {
        if (!("KOSPI".equals(stock.getMarketCode()) || "KOSDAQ".equals(stock.getMarketCode()))
                || stock.getStatus() == StockStatus.DELISTED) {
            throw new IllegalArgumentException(
                    "Only non-delisted KRX stocks are supported for " + collectionType + " collection");
        }
    }

    private static void ensureEndDateNotFuture(String marketCode, LocalDate endDate, Instant now) {
        ZoneId zone = marketZone(marketCode);
        if (endDate.isAfter(LocalDate.ofInstant(now, zone))) {
            throw new IllegalArgumentException("KIS EOD end date cannot be in the future for " + marketCode);
        }
    }

    private CompletedOpenSessions completedOpenDates(String marketCode, LocalDate startDate, LocalDate endDate,
            Instant now, String emptyMessage) {
        return completedOpenDates(marketCode, startDate, endDate, null, now, emptyMessage);
    }

    private CompletedOpenSessions completedListedOpenDates(Stock stock, LocalDate startDate, LocalDate endDate,
            Instant now, String emptyMessage) {
        return completedOpenDates(stock.getMarketCode(), startDate, endDate, stock.getListingDate(), now, emptyMessage);
    }

    private CompletedOpenSessions completedOpenDates(String marketCode, LocalDate startDate, LocalDate endDate,
            LocalDate listingDate, Instant now, String emptyMessage) {
        List<TradingCalendar> openSessions = verifiedOpenSessions(marketCode, startDate, endDate);
        if (listingDate != null) {
            openSessions = openSessions.stream()
                    .filter(session -> !session.getTradeDate().isBefore(listingDate))
                    .toList();
        }
        List<LocalDate> completedDates = new ArrayList<>(openSessions.size());
        Map<LocalDate, Instant> closesAtByDate = new HashMap<>(openSessions.size());
        for (TradingCalendar session : openSessions) {
            if (!isEodSessionComplete(session, now)) {
                throw new IllegalStateException(emptyMessage);
            }
            Instant closesAt = session.getClosesAt().toInstant();
            if (now.isBefore(closesAt)) {
                throw new IllegalStateException(emptyMessage);
            }
            completedDates.add(session.getTradeDate());
            closesAtByDate.put(session.getTradeDate(), closesAt);
        }
        return new CompletedOpenSessions(List.copyOf(completedDates), Map.copyOf(closesAtByDate));
    }

    static boolean isOperationalEodCutoffReached(Instant closesAt, Instant now) {
        if (closesAt == null || now == null) {
            throw new IllegalArgumentException("Session close time and current instant are required");
        }
        return !now.isBefore(closesAt.plus(OPERATIONAL_EOD_CUTOFF_BUFFER));
    }

    private static String resolveDataStatus(boolean complete, Instant closesAt, Instant now) {
        if (!complete) {
            return "INCOMPLETE";
        }
        return isOperationalEodCutoffReached(closesAt, now) ? "FINAL" : "PROVISIONAL";
    }

    private static BenchmarkDataStatus resolveBenchmarkDataStatus(boolean complete, Instant closesAt, Instant now) {
        if (!complete) {
            return BenchmarkDataStatus.INCOMPLETE;
        }
        return isOperationalEodCutoffReached(closesAt, now)
                ? BenchmarkDataStatus.FINAL
                : BenchmarkDataStatus.PROVISIONAL;
    }

    private record CompletedOpenSessions(List<LocalDate> dates, Map<LocalDate, Instant> closesAtByDate) {
        Instant closesAt(LocalDate tradeDate) {
            Instant closesAt = closesAtByDate.get(tradeDate);
            if (closesAt == null) {
                throw new IllegalStateException("Session close time is unknown for " + tradeDate);
            }
            return closesAt;
        }
    }

    static boolean isEodSessionComplete(TradingCalendar session, Instant now) {
        if (session == null || now == null) {
            throw new IllegalArgumentException("Trading session and current instant are required");
        }
        if (!session.isTradingDay()) return false;
        ZoneId zone = marketZone(session.getMarketCode());
        LocalDate marketToday = LocalDate.ofInstant(now, zone);
        LocalDate tradeDate = session.getTradeDate();
        if (session.getClosesAt() == null) {
            throw new IllegalStateException(
                    "Session close time is unknown for " + session.getMarketCode() + " " + tradeDate);
        }
        if (tradeDate.isBefore(marketToday)) return true;
        if (tradeDate.isAfter(marketToday)) return false;
        return !now.isBefore(session.getClosesAt().toInstant());
    }

    private static ZoneId marketZone(String marketCode) {
        return switch (marketCode) {
            case "KOSPI", "KOSDAQ" -> ZoneId.of("Asia/Seoul");
            case "NASDAQ", "NYSE" -> ZoneId.of("America/New_York");
            default -> throw new IllegalArgumentException("Unsupported KIS market calendar: " + marketCode);
        };
    }

    private List<TradingCalendar> verifiedOpenSessions(String marketCode, LocalDate startDate, LocalDate endDate) {
        Map<LocalDate, TradingCalendar> calendar = tradingCalendarPort.findAll(marketCode, startDate, endDate).stream()
                .collect(Collectors.toMap(TradingCalendar::getTradeDate, Function.identity(),
                        (left, right) -> { throw new IllegalStateException("Duplicate calendar date"); }));
        List<TradingCalendar> openSessions = new ArrayList<>();
        for (LocalDate date = startDate; !date.isAfter(endDate); date = date.plusDays(1)) {
            TradingCalendar day = calendar.get(date);
            if (day == null) throw new IllegalStateException("Trading calendar is unknown for " + marketCode + " " + date);
            if (day.isTradingDay()) openSessions.add(day);
        }
        return openSessions;
    }

    private static List<List<LocalDate>> calendarWindows(List<LocalDate> openDates, LocalDate startDate,
            LocalDate endDate, int maxCalendarDays) {
        List<List<LocalDate>> windows = new ArrayList<>();
        int cursor = 0;
        for (LocalDate windowStart = startDate; !windowStart.isAfter(endDate); windowStart = windowStart.plusDays(maxCalendarDays)) {
            LocalDate windowEnd = windowStart.plusDays(maxCalendarDays - 1L);
            if (windowEnd.isAfter(endDate)) windowEnd = endDate;
            int first = cursor;
            while (cursor < openDates.size() && !openDates.get(cursor).isAfter(windowEnd)) cursor++;
            if (cursor > first) windows.add(List.copyOf(openDates.subList(first, cursor)));
        }
        return windows;
    }

    private static void validateRange(Object target, LocalDate start, LocalDate end) {
        if (target == null || start == null || end == null || start.isAfter(end)) {
            throw new IllegalArgumentException("A valid source and date range are required");
        }
    }

    private static LocalDate parseDate(String value) {
        if (value == null || !value.matches("\\d{8}")) return null;
        try { return LocalDate.parse(value, java.time.format.DateTimeFormatter.BASIC_ISO_DATE); }
        catch (java.time.DateTimeException ex) { return null; }
    }

    private static boolean present(BigDecimal value) { return value != null; }
    private record KrxSessionHours(LocalTime open, LocalTime close) {}
    private record NormalizedOhlc(BigDecimal open, BigDecimal high, BigDecimal low, BigDecimal close) {}

    /**
     * KIS FHKST03010100 returns flat open/high/low (previous close or 0) with a different close valuation quote
     * on T+0 for zero-volume instruments; align OHLC to close only for that exact pattern.
     */
    private static NormalizedOhlc normalizeZeroVolumeQuote(
            BigDecimal open, BigDecimal high, BigDecimal low, BigDecimal close, Long volume) {
        if (volume != null && volume == 0L
                && open != null && high != null && low != null && close != null
                && open.compareTo(high) == 0 && high.compareTo(low) == 0 && high.compareTo(close) != 0) {
            return new NormalizedOhlc(close, close, close, close);
        }
        return new NormalizedOhlc(open, high, low, close);
    }
    private static BigDecimal decimal(String value) {
        if (value == null || value.isBlank()) return null;
        try { return new BigDecimal(value.trim()); }
        catch (NumberFormatException ex) { throw new IllegalArgumentException("Invalid numeric value in KIS response", ex); }
    }
    private static Long integer(String value) {
        if (value == null || value.isBlank()) return null;
        try { return Long.valueOf(value.trim()); }
        catch (NumberFormatException ex) { throw new IllegalArgumentException("Invalid integer in KIS response", ex); }
    }
    private static BigDecimal price(BigDecimal value) { return scaled(value, PRICE_PRECISION, 4); }
    private static BigDecimal amount(BigDecimal value) { return scaled(value, AMOUNT_PRECISION, 2); }
    private static Map<InvestorSourceType, InvestorFlows> investorFlows(KisInvestorTradeByStockDaily row) {
        Map<InvestorSourceType, InvestorFlows> values = new EnumMap<>(InvestorSourceType.class);
        if (row == null) return values;
        values.put(InvestorSourceType.FOREIGN, new InvestorFlows(row.foreignNetQuantity(), row.foreignNetAmount()));
        values.put(InvestorSourceType.INSTITUTION_TOTAL,
                new InvestorFlows(row.institutionNetQuantity(), row.institutionNetAmount()));
        values.put(InvestorSourceType.INDIVIDUAL, new InvestorFlows(row.individualNetQuantity(), row.individualNetAmount()));
        values.put(InvestorSourceType.FINANCIAL_INVESTMENT,
                new InvestorFlows(row.financialInvestmentNetQuantity(), row.financialInvestmentNetAmount()));
        values.put(InvestorSourceType.INSURANCE, new InvestorFlows(row.insuranceNetQuantity(), row.insuranceNetAmount()));
        values.put(InvestorSourceType.TRUST, new InvestorFlows(row.trustNetQuantity(), row.trustNetAmount()));
        values.put(InvestorSourceType.PRIVATE_FUND, new InvestorFlows(row.privateFundNetQuantity(), row.privateFundNetAmount()));
        values.put(InvestorSourceType.BANK, new InvestorFlows(row.bankNetQuantity(), row.bankNetAmount()));
        values.put(InvestorSourceType.PENSION, new InvestorFlows(row.pensionNetQuantity(), row.pensionNetAmount()));
        values.put(InvestorSourceType.MERCHANT_BANK,
                new InvestorFlows(row.merchantBankNetQuantity(), row.merchantBankNetAmount()));
        values.put(InvestorSourceType.OTHER_ORGANIZATION,
                new InvestorFlows(row.otherOrganizationNetQuantity(), row.otherOrganizationNetAmount()));
        values.put(InvestorSourceType.OTHER_CORPORATE,
                new InvestorFlows(row.otherCorporateNetQuantity(), row.otherCorporateNetAmount()));
        values.put(InvestorSourceType.OTHER, new InvestorFlows(row.otherNetQuantity(), row.otherNetAmount()));
        return values;
    }

    private static BigDecimal investorQuantity(String raw) {
        return scaledSigned(signedDecimal(raw), 19, 6);
    }

    private static BigDecimal investorAmount(String raw) {
        BigDecimal value = signedDecimal(raw);
        return value == null ? null : scaledSigned(value.multiply(KIS_INVESTOR_AMOUNT_UNIT), AMOUNT_PRECISION, 2);
    }

    private static BigDecimal signedDecimal(String value) {
        if (value == null || value.isBlank()) return null;
        try { return new BigDecimal(value.replace(",", "").trim()); }
        catch (NumberFormatException ex) { throw new IllegalArgumentException("Invalid investor value in KIS response", ex); }
    }

    private record InvestorFlows(String quantity, String amount) {}

    private static BigDecimal scaled(BigDecimal value, int precision, int scale) {
        if (value == null) return null;
        BigDecimal result;
        try { result = value.setScale(scale, RoundingMode.UNNECESSARY); }
        catch (ArithmeticException ex) { throw new IllegalArgumentException("KIS numeric precision exceeds storage scale", ex); }
        if (result.signum() < 0 || result.precision() > precision) throw new IllegalArgumentException("KIS numeric value is outside storage range");
        return result;
    }
    private static BigDecimal scaledSigned(BigDecimal value, int precision, int scale) {
        if (value == null) return null;
        BigDecimal result;
        try { result = value.setScale(scale, RoundingMode.UNNECESSARY); }
        catch (ArithmeticException ex) { throw new IllegalArgumentException("KIS investor value exceeds storage scale", ex); }
        if (result.precision() > precision) throw new IllegalArgumentException("KIS investor value is outside storage range");
        return result;
    }
}
