package org.stockwellness.application.service.watchlist;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.stockwellness.application.port.in.watchlist.dto.WatchlistItemListResponse;
import org.stockwellness.application.port.out.watchlist.StockDataPort;
import org.stockwellness.application.port.out.watchlist.WatchlistPort;
import org.stockwellness.application.port.out.stock.StockPort;
import org.stockwellness.domain.member.LoginType;
import org.stockwellness.domain.member.Member;
import org.stockwellness.domain.stock.Currency;
import org.stockwellness.domain.stock.MarketType;
import org.stockwellness.domain.stock.Stock;
import org.stockwellness.domain.stock.StockStatus;
import org.stockwellness.domain.watchlist.WatchlistGroup;
import org.stockwellness.domain.watchlist.WatchlistItem;
import org.stockwellness.global.error.ErrorCode;
import org.stockwellness.global.error.exception.GlobalException;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;

@ExtendWith(MockitoExtension.class)
class WatchlistServiceDataTest {

    @InjectMocks
    private WatchlistService watchlistService;

    @Mock
    private WatchlistPort watchlistPort;
    @Mock
    private StockDataPort stockDataPort;
    @Mock
    private StockPort stockPort;

    @Test
    void getItems가_상세_데이터를_포함하여_반환한다() {
        // given
        Long memberId = 1L;
        Long groupId = 1L;
        Member member = Member.register("test@test.com", "tester", LoginType.GOOGLE);
        ReflectionTestUtils.setField(member, "id", memberId);
        
        WatchlistGroup group = WatchlistGroup.create(member, "테스트 그룹");
        ReflectionTestUtils.setField(group, "id", groupId);

        Stock stock = Stock.of("000660", "KR7000660001", "SK하이닉스", MarketType.KOSPI, Currency.KRW, null, StockStatus.ACTIVE);
        ReflectionTestUtils.setField(stock, "id", 100L);

        WatchlistItem item = WatchlistItem.create(group, stock);
        
        given(watchlistPort.findGroupById(groupId)).willReturn(Optional.of(group));
        given(watchlistPort.findItemsWithStock(group)).willReturn(List.of(item));
        
        StockDataPort.StockWellnessDetail detail = new StockDataPort.StockWellnessDetail(
                "KR7000660001",
                new BigDecimal("180000"),
                new BigDecimal("2.5"),
                new BigDecimal("65.0"),
                "중립",
                "정배열 추세"
        );
        given(stockDataPort.getStockDetails(any())).willReturn(Map.of(100L, detail));

        // when
        WatchlistItemListResponse response = watchlistService.getItems(memberId, groupId);

        // then
        assertThat(response.items()).hasSize(1);
        assertThat(response.items().get(0).currentPrice()).isEqualByComparingTo("180000");
        assertThat(response.items().get(0).rsiStatus()).isEqualTo("중립");
        assertThat(response.items().get(0).aiInsight()).isEqualTo("정배열 추세");
    }

    @Test
    void removeItemResolvesTickerToStockAndKeepsSoftDeletedItem() {
        Member member = member(1L);
        WatchlistGroup group = group(member, 1L);
        Stock stock = stock(100L);
        group.addItem(stock);
        given(watchlistPort.findGroupById(1L)).willReturn(Optional.of(group));
        given(stockPort.loadStockByTicker("000660")).willReturn(Optional.of(stock));

        watchlistService.removeItem(1L, 1L, "000660");

        assertThat(group.getItems()).hasSize(1);
        assertThat(group.getItems().getFirst().getDeletedAt()).isNotNull();
    }

    @Test
    void updateItemNoteResolvesTickerToStockIdentity() {
        Member member = member(1L);
        WatchlistGroup group = group(member, 1L);
        Stock stock = stock(100L);
        group.addItem(stock);
        given(watchlistPort.findGroupById(1L)).willReturn(Optional.of(group));
        given(stockPort.loadStockByTicker("000660")).willReturn(Optional.of(stock));

        watchlistService.updateItemNote(1L, 1L, "000660", "메모");

        assertThat(group.getItems().getFirst().getNote()).isEqualTo("메모");
    }

    @Test
    void addItemAddsKoreanStock() {
        WatchlistGroup group = group(member(1L), 1L);
        given(watchlistPort.findGroupById(1L)).willReturn(Optional.of(group));
        given(stockPort.loadStockByTicker("000660")).willReturn(Optional.of(stock(100L)));

        watchlistService.addItem(1L, 1L, "000660", "메모");

        assertThat(group.getItems()).hasSize(1);
    }

    @Test
    void addItemRejectsUsStockAsNotFound() {
        WatchlistGroup group = group(member(1L), 1L);
        Stock apple = Stock.of("AAPL", null, "Apple Inc.", MarketType.NASDAQ, Currency.USD, null, StockStatus.ACTIVE);
        given(watchlistPort.findGroupById(1L)).willReturn(Optional.of(group));
        given(stockPort.loadStockByTicker("AAPL")).willReturn(Optional.of(apple));

        assertThatThrownBy(() -> watchlistService.addItem(1L, 1L, "AAPL", null))
                .isInstanceOf(GlobalException.class)
                .extracting(exception -> ((GlobalException) exception).getErrorCode())
                .isEqualTo(ErrorCode.STOCK_NOT_FOUND);
        assertThat(group.getItems()).isEmpty();
    }

    private static Member member(Long id) {
        Member member = Member.register("test@test.com", "tester", LoginType.GOOGLE);
        ReflectionTestUtils.setField(member, "id", id);
        return member;
    }

    private static WatchlistGroup group(Member member, Long id) {
        WatchlistGroup group = WatchlistGroup.create(member, "테스트 그룹");
        ReflectionTestUtils.setField(group, "id", id);
        return group;
    }

    private static Stock stock(Long id) {
        Stock stock = Stock.of("000660", "KR7000660001", "SK하이닉스", MarketType.KOSPI, Currency.KRW, null, StockStatus.ACTIVE);
        ReflectionTestUtils.setField(stock, "id", id);
        return stock;
    }
}
