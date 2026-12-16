package org.stockwellness.domain.stock;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.stockwellness.domain.shared.AbstractEntity;
import static jakarta.persistence.EnumType.STRING;
import static lombok.AccessLevel.PROTECTED;

/**
 * 종목 통합 엔티티
 *
 * <p>국내(KOSPI/KOSDAQ) 종목은 KIS 마스터 파일 동기화 Job을 통해 자동 등록/갱신됩니다.
 * 해외(NASDAQ/NYSE/AMEX) 종목은 별도 수집 경로를 통해 등록됩니다.
 */
@Getter
@NoArgsConstructor(access = PROTECTED)
@Entity
@Table(
        name = "stock",
        uniqueConstraints = @UniqueConstraint(name = "uq_stock_market_ticker", columnNames = {"market_code", "ticker"}),
        indexes = {
                @Index(name = "idx_stock_ticker", columnList = "ticker"),
                @Index(name = "idx_stock_name", columnList = "name"),
                @Index(name = "idx_stock_status", columnList = "status"),
                @Index(name = "idx_stock_ticker_name", columnList = "ticker, name")
        }
)
public class Stock extends AbstractEntity {

    // ── 공통 식별 정보 ─────────────────────────────────────────────────────────

    /**
     * 단축코드 / 티커 (e.g. "005930", "AAPL")
     */
    @Column(nullable = false, length = 20)
    private String ticker;

    @Column(name = "market_code", nullable = false, length = 20, updatable = false)
    private String marketCode;

    @Column(name = "listed_shares")
    private Long listedShares;

    @Column(name = "listed_shares_as_of")
    private LocalDate listedSharesAsOf;

    @Column(name = "source_updated_at")
    private java.time.OffsetDateTime sourceUpdatedAt;

    /**
     * 표준코드 / ISIN (e.g. "KR7005930003")
     */
    @Column(length = 20)
    private String standardCode;

    /**
     * 종목명
     */
    @Column(nullable = false, length = 100)
    private String name;

    // ── 공통 분류 정보 ─────────────────────────────────────────────────────────

    @Enumerated(STRING)
    @Column(nullable = false, length = 20)
    private MarketType marketType;

    @Enumerated(STRING)
    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(nullable = false, length = 3)
    private Currency currency;

    /**
     * 업종 정보 (대/중/소분류 코드 및 매핑된 업종명)
     */
    @Embedded
    private StockSector sector;

    // ── 공통 상태 ──────────────────────────────────────────────────────────────

    @Enumerated(STRING)
    @Column(nullable = false, length = 20)
    private StockStatus status;

    /**
     * 포트폴리오 편입 종목 여부 (정밀 수집 대상)
     */
    @Column(nullable = false)
    private boolean isPremiumTracking;

    // ── 국내 전용: 종목 기본 정보 (KIS 마스터) ────────────────────────────────

    /**
     * 그룹코드 (ST=주식, EF=ETF 등). 해외 종목은 null.
     */
    @Column(name = "group_code", length = 5)
    private String groupCode;

    /**
     * 시가총액 규모 (1=대형, 2=중형, 3=소형, 0=기타). 해외 종목은 null.
     */
    @Column(name = "market_cap_size", length = 5)
    private String marketCapSize;

    /**
     * 상장일자. 해외 종목은 null.
     */
    @Column(name = "listing_date")
    private LocalDate listingDate;

    /**
     * 액면가 (원). 해외 종목은 null.
     */
    @Column(name = "par_value")
    private Long parValue;

    /**
     * 결산월. 해외 종목은 null.
     */
    @Column(name = "fiscal_month", length = 2)
    private String fiscalMonth;

    /**
     * 우선주 여부. 해외 종목은 false.
     */
    @Column(name = "is_preferred", nullable = false)
    private boolean isPreferred;

    // ── 국내 전용: 투자위험/주의 (KIS 마스터, 임베디드) ──────────────────────

    @Embedded
    private StockTradingStatus tradingStatus;

    @Embedded
    private StockWarningStatus warningStatus;

    @Embedded
    private StockOverheatStatus overheatStatus;

    // ── 팩토리 메서드 ──────────────────────────────────────────────────────────

    /**
     * 해외 종목 생성
     */
    public static Stock of(
            String ticker,
            String standardCode,
            String name,
            MarketType marketType,
            Currency currency,
            StockSector sector,
            StockStatus status
    ) {
        if (marketType == null || marketType == MarketType.INDEX) {
            throw new IllegalArgumentException("Stock market must identify a listed market");
        }
        Stock s = new Stock();
        s.ticker = ticker.replaceAll("[^0-9A-Za-z]", "").toUpperCase();
        s.standardCode = standardCode;
        s.name = name;
        s.marketType = marketType;
        s.marketCode = marketCodeFor(marketType);
        s.currency = currency;
        s.sector = (sector != null) ? sector : StockSector.empty();
        s.status = status;
        s.isPremiumTracking = false;
        s.isPreferred = false;
        s.tradingStatus = StockTradingStatus.defaultValue();
        s.warningStatus = StockWarningStatus.defaultValue();
        s.overheatStatus = StockOverheatStatus.defaultValue();
        return s;
    }

    /**
     * 코스피 종목 생성
     */
    public static Stock ofKospi(KospiItem item, StockSector sector) {
        Stock s = new Stock();
        s.ticker = item.shortCode();
        s.standardCode = item.isinCode();
        s.name = item.koreanName();
        s.marketType = MarketType.KOSPI;
        s.marketCode = "KOSPI";
        s.currency = Currency.KRW;
        s.sector = sector;
        s.status = resolveStatus(item);
        s.isPremiumTracking = false;
        s.groupCode = item.groupCode();
        s.marketCapSize = item.marketCapSize();
        s.listingDate = parseDate(item.listingDate());
        s.parValue = parseLong(item.parValue());
        s.fiscalMonth = item.fiscalMonth();
        s.isPreferred = !"0".equals(item.preferredStockType());
        s.tradingStatus = StockTradingStatus.ofKospi(item);
        s.warningStatus = StockWarningStatus.ofKospi(item);
        s.overheatStatus = StockOverheatStatus.ofKospi(item);
        return s;
    }

    /**
     * 코스닥 종목 생성
     */
    public static Stock ofKosdaq(KosdaqItem item, StockSector sector) {
        Stock s = new Stock();
        s.ticker = item.shortCode();
        s.standardCode = item.isinCode();
        s.name = item.koreanName();
        s.marketType = MarketType.KOSDAQ;
        s.marketCode = "KOSDAQ";
        s.currency = Currency.KRW;
        s.sector = sector;
        s.status = resolveStatus(item);
        s.isPremiumTracking = false;
        s.groupCode = item.groupCode();
        s.marketCapSize = item.marketCapSize();
        s.listingDate = parseDate(item.listingDate());
        s.parValue = parseLong(item.parValue());
        s.fiscalMonth = item.fiscalMonth();
        s.isPreferred = !"0".equals(item.preferredStockType());
        s.tradingStatus = StockTradingStatus.ofKosdaq(item);
        s.warningStatus = StockWarningStatus.ofKosdaq(item);
        s.overheatStatus = StockOverheatStatus.ofKosdaq(item);
        return s;
    }

    // ── 변경 메서드 ────────────────────────────────────────────────────────────

    public void updateFromKospi(KospiItem item, StockSector sector) {
        this.standardCode = item.isinCode();
        this.name = item.koreanName();
        this.sector = sector;
        this.status = resolveStatus(item);
        this.groupCode = item.groupCode();
        this.marketCapSize = item.marketCapSize();
        updateListingDate(item.listingDate());
        this.parValue = parseLong(item.parValue());
        this.fiscalMonth = item.fiscalMonth();
        this.isPreferred = !"0".equals(item.preferredStockType());
        this.tradingStatus = StockTradingStatus.ofKospi(item);
        this.warningStatus = StockWarningStatus.ofKospi(item);
        this.overheatStatus = StockOverheatStatus.ofKospi(item);
    }

    public void updateFromKosdaq(KosdaqItem item, StockSector sector) {
        this.standardCode = item.isinCode();
        this.name = item.koreanName();
        this.sector = sector;
        this.status = resolveStatus(item);
        this.groupCode = item.groupCode();
        this.marketCapSize = item.marketCapSize();
        updateListingDate(item.listingDate());
        this.parValue = parseLong(item.parValue());
        this.fiscalMonth = item.fiscalMonth();
        this.isPreferred = !"0".equals(item.preferredStockType());
        this.tradingStatus = StockTradingStatus.ofKosdaq(item);
        this.warningStatus = StockWarningStatus.ofKosdaq(item);
        this.overheatStatus = StockOverheatStatus.ofKosdaq(item);
    }

    // ── 비즈니스 메서드 ────────────────────────────────────────────────────────

    public void enablePremiumTracking() {
        this.isPremiumTracking = true;
    }

    public void haltTrading() {
        this.status = StockStatus.HALTED;
    }

    public void resumeTrading() {
        this.status = StockStatus.ACTIVE;
    }

    public void delist() {
        this.status = StockStatus.DELISTED;
        this.isPremiumTracking = false;
    }

    public String resolveSectorName() {
        String label = sector == null ? null : sector.getSectorName();
        if (!StockSector.isRawUnmappedCode(label) && !StockSector.UNCLASSIFIED.equals(label.trim())) {
            return label.trim();
        }
        String group = groupCode == null ? "" : groupCode.trim();
        return switch (group) {
            case "EF" -> "ETF";
            case "EN" -> "ETN";
            default -> StockSector.UNCLASSIFIED;
        };
    }

    // ── 내부 헬퍼 ─────────────────────────────────────────────────────────────

    private static String marketCodeFor(MarketType marketType) {
        return marketType.name();
    }

    private static StockStatus resolveStatus(KospiItem item) {
        if ("Y".equals(item.tradingHalt())) return StockStatus.HALTED;
        if ("Y".equals(item.administeredStock())) return StockStatus.ADMINISTRATIVE;
        return StockStatus.ACTIVE;
    }

    private static StockStatus resolveStatus(KosdaqItem item) {
        if ("Y".equals(item.tradingHalt())) return StockStatus.HALTED;
        if ("Y".equals(item.administeredStock())) return StockStatus.ADMINISTRATIVE;
        return StockStatus.ACTIVE;
    }

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.BASIC_ISO_DATE;

    private static LocalDate parseDate(String raw) {
        try {
            return LocalDate.parse(raw, DATE_FMT);
        } catch (Exception e) {
            return null;
        }
    }

    private void updateListingDate(String raw) {
        LocalDate parsed = parseDate(raw);
        if (parsed != null) this.listingDate = parsed;
    }

    private static Long parseLong(String raw) {
        try {
            return Long.parseLong(raw.strip().replaceAll("^0+$", "0"));
        } catch (Exception e) {
            return null;
        }
    }
}
