package org.stockwellness.adapter.out.persistence.stock;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.stockwellness.adapter.out.persistence.stock.repository.StockRepository;
import org.stockwellness.domain.stock.Currency;
import org.stockwellness.domain.stock.MarketType;
import org.stockwellness.domain.stock.Stock;
import org.stockwellness.domain.stock.StockStatus;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;

@ExtendWith(MockitoExtension.class)
class StockAdapterTest {

    @Mock private StockRepository stockRepository;
    @InjectMocks private StockAdapter stockAdapter;

    @ParameterizedTest
    @CsvSource({"KOSPI,true", "KOSDAQ,true", "NASDAQ,false", "NYSE,false", "AMEX,false"})
    void existsByTicker_recognizes_only_korean_markets(MarketType market, boolean expected) {
        given(stockRepository.findAllByTicker("TICKER")).willReturn(List.of(
                Stock.of("TICKER", null, "종목", market, Currency.KRW, null, StockStatus.ACTIVE)));

        assertThat(stockAdapter.existsByTicker("TICKER")).isEqualTo(expected);
    }

    @Test
    void existsByTicker_is_false_for_an_unknown_ticker() {
        given(stockRepository.findAllByTicker("UNKNOWN")).willReturn(List.of());

        assertThat(stockAdapter.existsByTicker("UNKNOWN")).isFalse();
    }
}
