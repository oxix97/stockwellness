package org.stockwellness.application.service.stock;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Slice;
import org.stockwellness.adapter.out.persistence.stock.repository.StockRepository;
import org.stockwellness.application.port.in.stock.query.SearchStockQuery;
import org.stockwellness.application.port.in.stock.result.StockDetailResult;
import org.stockwellness.application.port.in.stock.result.StockSearchResult;
import org.stockwellness.application.port.out.stock.StockPricePort;
import org.stockwellness.application.port.out.stock.PriceObservation;
import org.stockwellness.application.port.out.stock.StockPriceReadPort;
import org.stockwellness.domain.stock.Currency;
import org.stockwellness.domain.stock.MarketType;
import org.stockwellness.domain.stock.Stock;
import org.stockwellness.domain.stock.StockSector;
import org.stockwellness.domain.stock.StockStatus;
import org.stockwellness.domain.stock.event.StockSearchEvent;
import org.stockwellness.domain.stock.exception.StockPriceException;
import org.stockwellness.domain.stock.price.StockPrice;
import org.stockwellness.domain.stock.price.PriceBasis;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.stockwellness.global.error.ErrorCode.STOCK_NOT_FOUND;

@ExtendWith(MockitoExtension.class)
@DisplayName("StockService 단위 테스트")
class StockServiceTest {

    @Mock
    private StockRepository stockRepository;

    @Mock
    private StockPriceReadPort stockPriceReadPort;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    @InjectMocks
    private StockService stockService;

    @Test
    @DisplayName("종목 상세 조회 시 시세 정보가 있으면 변동률이 정확히 계산된다")
    void getStockDetail_with_price() {
        // Given
        String ticker = "005930";
        StockSector sector = StockSector.of(null, null, null, "Information Technology");
        Stock stock = Stock.of(ticker, "KR7005930003", "삼성전자", MarketType.KOSPI, Currency.KRW, sector, StockStatus.ACTIVE);
        ReflectionTestUtils.setField(stock, "id", 1L);

        given(stockRepository.findByTicker(ticker)).willReturn(Optional.of(stock));
        given(stockPriceReadPort.recent(Set.of(1L), "KRX", LocalDate.now(), 2, PriceBasis.RAW))
                .willReturn(Map.of(1L, List.of(
                        observation(1L, LocalDate.now(), "80000"),
                        observation(1L, LocalDate.now().minusDays(1), "78000"))));

        // When
        StockDetailResult result = stockService.getStockDetail(ticker);

        // Then
        assertThat(result.ticker()).isEqualTo(ticker);
        assertThat(result.currentPrice()).isEqualByComparingTo(BigDecimal.valueOf(80000));
        assertThat(result.priceChange()).isEqualByComparingTo(BigDecimal.valueOf(2000));
        assertThat(result.fluctuationRate()).isEqualByComparingTo(new BigDecimal("2.5600")); // (2000/78000) -> 0.0256 * 100
        assertThat(result.rsi14()).isNull();
        assertThat(result.aiInsight()).isEqualTo("기술적 지표 집계 중입니다.");
    }

    @Test
    @DisplayName("종목 상세 조회 시 시세 정보가 없으면 가격 필드는 null과 안전한 안내 문구로 반환한다")
    void getStockDetail_without_price() {
        // Given
        String ticker = "005930";
        StockSector sector = StockSector.of(null, null, null, "Information Technology");
        Stock stock = Stock.of(ticker, "KR7005930003", "삼성전자", MarketType.KOSPI, Currency.KRW, sector, StockStatus.ACTIVE);
        ReflectionTestUtils.setField(stock, "id", 1L);

        given(stockRepository.findByTicker(ticker)).willReturn(Optional.of(stock));
        given(stockPriceReadPort.recent(Set.of(1L), "KRX", LocalDate.now(), 2, PriceBasis.RAW))
                .willReturn(Map.of(1L, List.of()));

        // When
        StockDetailResult result = stockService.getStockDetail(ticker);

        // Then
        assertThat(result.baseDate()).isNull();
        assertThat(result.currentPrice()).isNull();
        assertThat(result.priceChange()).isNull();
        assertThat(result.fluctuationRate()).isNull();
        assertThat(result.openPrice()).isNull();
        assertThat(result.highPrice()).isNull();
        assertThat(result.lowPrice()).isNull();
        assertThat(result.volume()).isNull();
        assertThat(result.tradingValue()).isNull();
        assertThat(result.marketCap()).isNull();
        assertThat(result.aiInsight()).isEqualTo("시세 데이터가 없어 분석할 수 없습니다.");
    }

    @Test
    @DisplayName("이전 거래일 가격이 없으면 변동률을 0으로 만들지 않는다")
    void getStockDetail_without_previous_price() {
        String ticker = "005930";
        StockSector sector = StockSector.of(null, null, null, "Information Technology");
        Stock stock = Stock.of(ticker, "KR7005930003", "삼성전자", MarketType.KOSPI, Currency.KRW, sector, StockStatus.ACTIVE);
        ReflectionTestUtils.setField(stock, "id", 1L);
        given(stockRepository.findByTicker(ticker)).willReturn(Optional.of(stock));
        given(stockPriceReadPort.recent(Set.of(1L), "KRX", LocalDate.now(), 2, PriceBasis.RAW))
                .willReturn(Map.of(1L, List.of(observation(1L, LocalDate.now(), "80000"))));

        StockDetailResult result = stockService.getStockDetail(ticker);

        assertThat(result.currentPrice()).isEqualByComparingTo("80000");
        assertThat(result.priceChange()).isNull();
        assertThat(result.fluctuationRate()).isNull();
    }

    @Test
    @DisplayName("존재하지 않는 종목 상세 조회는 S001 표준 예외를 반환한다")
    void getStockDetail_unknown_ticker_throws_stock_not_found() {
        String ticker = "999999";
        given(stockRepository.findByTicker(ticker)).willReturn(Optional.empty());

        assertThatThrownBy(() -> stockService.getStockDetail(ticker))
                .isInstanceOf(StockPriceException.class)
                .extracting(exception -> ((StockPriceException) exception).getErrorCode())
                .isEqualTo(STOCK_NOT_FOUND);
    }

    @Test
    @DisplayName("수집만 하는 미국 종목의 상세 조회는 없는 종목으로 응답한다")
    void getStockDetail_us_stock_throws_stock_not_found() {
        Stock apple = Stock.of("AAPL", null, "Apple Inc.", MarketType.NASDAQ, Currency.USD, null, StockStatus.ACTIVE);
        given(stockRepository.findByTicker("AAPL")).willReturn(Optional.of(apple));

        assertThatThrownBy(() -> stockService.getStockDetail("AAPL"))
                .isInstanceOf(StockPriceException.class)
                .extracting(exception -> ((StockPriceException) exception).getErrorCode())
                .isEqualTo(STOCK_NOT_FOUND);
        verifyNoInteractions(stockPriceReadPort);
    }

    @Test
    @DisplayName("종목 검색 시 검색 이벤트가 발행된다")
    void searchStocks_publishes_event() {
        // Given
        SearchStockQuery query = new SearchStockQuery("삼성", null, null, null, null, 0, 10);
        given(stockRepository.searchByCondition(any(), any(), any(), any(), any(), any()))
                .willReturn(new PageImpl<>(List.of()));

        // When
        Slice<StockSearchResult> result = stockService.searchStocks(query);

        // Then
        verify(eventPublisher).publishEvent(any(StockSearchEvent.class));
    }

    @Test
    @DisplayName("섹터가 미지정(null)인 종목 상세 조회는 500 없이 미분류 섹터로 반환한다")
    void getStockDetail_when_sector_is_null_returns_unclassified() {
        String ticker = "964004";
        Stock stock = Stock.of(ticker, null, "격리검증 오류주", MarketType.KOSPI, Currency.KRW, null, StockStatus.ACTIVE);
        ReflectionTestUtils.setField(stock, "id", 64004L);
        ReflectionTestUtils.setField(stock, "sector", null);
        given(stockRepository.findByTicker(ticker)).willReturn(Optional.of(stock));
        given(stockPriceReadPort.recent(Set.of(64004L), "KRX", LocalDate.now(), 2, PriceBasis.RAW))
                .willReturn(Map.of());

        StockDetailResult result = stockService.getStockDetail(ticker);

        assertThat(result.ticker()).isEqualTo(ticker);
        assertThat(result.sectorName()).isEqualTo("미분류");
        assertThat(result.currentPrice()).isNull();
    }

    @Test
    @DisplayName("저장된 raw 업종 코드(0000)는 groupCode에 따라 ETF/ETN/미분류로 정규화한다")
    void resolveSectorName_normalizes_persisted_raw_sector_codes() {
        assertThat(stockWithRawSector("0191M0", "0000", "EF").resolveSectorName()).isEqualTo("ETF");
        assertThat(stockWithRawSector("0191M1", "0001", "EN").resolveSectorName()).isEqualTo("ETN");
        assertThat(stockWithRawSector("0091L0", "0000", "ST").resolveSectorName()).isEqualTo("미분류");
        assertThat(stockWithRawSector("0091L1", "0000", null).resolveSectorName()).isEqualTo("미분류");
        assertThat(stockWithRawSector("005930", "전기·전자", "ST").resolveSectorName()).isEqualTo("전기·전자");
    }

    @Test
    @DisplayName("마스터 동기화에서 미분류로 저장한 종목도 ETF/ETN 분류를 잃지 않는다")
    void sectorGroupFallbackAfterMasterSync() {
        StockSector unmapped = StockSector.of("0000", "0000", "0000", Map.of());
        Stock etf = Stock.of("0191M0", null, "테스트 ETF", MarketType.KOSPI, Currency.KRW, unmapped, StockStatus.ACTIVE);
        Stock etn = Stock.of("0191M1", null, "테스트 ETN", MarketType.KOSPI, Currency.KRW, unmapped, StockStatus.ACTIVE);
        ReflectionTestUtils.setField(etf, "groupCode", "EF");
        ReflectionTestUtils.setField(etn, "groupCode", "EN");

        assertThat(etf.resolveSectorName()).isEqualTo("ETF");
        assertThat(etn.resolveSectorName()).isEqualTo("ETN");
        assertThat(stockWithRawSector("005930", "전기·전자", "EF").resolveSectorName()).isEqualTo("전기·전자");
    }

    @Test
    @DisplayName("종목 상세·신규상장·검색 응답은 저장된 0000 업종명을 노출하지 않는다")
    void stockEndpoints_never_expose_raw_sector_code() {
        Stock etf = stockWithRawSector("0191M0", "0000", "EF");
        Stock newListing = stockWithRawSector("0091L0", "0000", "ST");
        ReflectionTestUtils.setField(etf, "id", 191L);
        given(stockRepository.findByTicker("0191M0")).willReturn(Optional.of(etf));
        given(stockPriceReadPort.recent(Set.of(191L), "KRX", LocalDate.now(), 2, PriceBasis.RAW)).willReturn(Map.of());
        given(stockRepository.findNewListings(any())).willReturn(List.of(newListing));
        given(stockRepository.searchByCondition(any(), any(), any(), any(), any(), any()))
                .willReturn(new PageImpl<>(List.of(etf, newListing)));

        assertThat(stockService.getStockDetail("0191M0").sectorName()).isEqualTo("ETF");
        assertThat(stockService.getNewListings()).extracting(StockSearchResult::sectorName).containsExactly("미분류");
        assertThat(stockService.searchStocks(new SearchStockQuery(null, null, null, null, null, 0, 10)))
                .extracting(StockSearchResult::sectorName).containsExactly("ETF", "미분류");
    }

    private static Stock stockWithRawSector(String ticker, String sectorName, String groupCode) {
        Stock stock = Stock.of(ticker, null, "테스트" + ticker, MarketType.KOSPI, Currency.KRW,
                StockSector.of("0000", "0000", "0000", sectorName), StockStatus.ACTIVE);
        ReflectionTestUtils.setField(stock, "groupCode", groupCode);
        return stock;
    }

    private static PriceObservation observation(Long stockId, LocalDate date, String close) {
        BigDecimal value = new BigDecimal(close);
        return new PriceObservation(stockId, date, "KRX", PriceBasis.RAW, value, value, value, value,
                100L, BigDecimal.TEN, "FINAL", 1);
    }
}
