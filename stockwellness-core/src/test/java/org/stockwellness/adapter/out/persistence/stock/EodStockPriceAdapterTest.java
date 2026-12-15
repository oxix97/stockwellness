package org.stockwellness.adapter.out.persistence.stock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ParameterizedPreparedStatementSetter;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.stockwellness.application.port.out.outbox.OutboxPort;
import org.stockwellness.config.KafkaTopicConfig;
import org.stockwellness.domain.outbox.OutboxEvent;
import org.stockwellness.domain.stock.Stock;
import org.stockwellness.domain.stock.event.MarketDataRevisionEvent;
import org.stockwellness.domain.stock.price.EodStockPrice;
import org.stockwellness.domain.stock.price.StockPriceAdjustment;

@ExtendWith(MockitoExtension.class)
class EodStockPriceAdapterTest {
    private static final long STOCK_ID = 10L;
    private static final LocalDate TRADE_DATE = LocalDate.of(2026, 10, 2);
    private static final String QUOTE_SCOPE = "KRX";

    @Mock private JdbcTemplate jdbc;
    @Mock private OutboxPort outboxPort;
    private ObjectMapper objectMapper;
    private EodStockPriceAdapter adapter;
    private Stock stock;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper().findAndRegisterModules()
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        adapter = new EodStockPriceAdapter(jdbc, outboxPort, objectMapper);
        stock = mock(Stock.class);
        lenient().when(stock.getId()).thenReturn(STOCK_ID);
    }

    @Test
    void empty_and_null_inputs_do_not_touch_db_or_outbox() {
        adapter.upsertAdjustments(null);
        adapter.upsertAdjustments(List.of());
        adapter.upsertObservations(null, null);
        adapter.upsertObservations(List.of(), List.of());

        verifyNoInteractions(jdbc, outboxPort);
    }

    @Test
    void duplicate_or_null_adjustment_keys_fail_before_any_db_or_outbox_call() {
        StockPriceAdjustment first = adjustment(TRADE_DATE.plusDays(1), "95");
        StockPriceAdjustment duplicate = adjustment(TRADE_DATE.plusDays(2), "90");

        assertThatThrownBy(() -> adapter.upsertAdjustments(List.of(first, duplicate)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("duplicate");
        assertThatThrownBy(() -> adapter.upsertAdjustments(Collections.singletonList(null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> adapter.upsertObservations(List.of(finalPrice("100")), List.of(first, duplicate)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("duplicate");

        verifyNoInteractions(jdbc, outboxPort);
    }

    @Test
    void adjustment_without_parent_stock_price_row_does_not_increment_revision_or_emit_outbox() {
        stubQueries(null, null);

        adapter.upsertAdjustments(List.of(adjustment(TRADE_DATE.plusDays(1), "95")));

        verifyAdjustmentBatchOnly();
        verifyNoInteractions(outboxPort);
    }

    @Test
    void adjustment_on_provisional_or_incomplete_parent_does_not_increment_revision_or_emit_outbox() {
        for (String status : List.of("PROVISIONAL", "INCOMPLETE")) {
            stubQueries(new PriceRow(1, status, "100"), new AdjustmentRow(TRADE_DATE.plusDays(1), "100", "KIS:ADJ"));

            adapter.upsertAdjustments(List.of(adjustment(TRADE_DATE.plusDays(2), "50")));
        }

        verify(jdbc, times(2)).batchUpdate(org.mockito.ArgumentMatchers.contains("INSERT INTO stock_price_adjustment"),
                any(Collection.class), anyInt(), any(ParameterizedPreparedStatementSetter.class));
        verify(jdbc, never()).batchUpdate(org.mockito.ArgumentMatchers.contains("UPDATE stock_price_daily"),
                any(Collection.class), anyInt(), any(ParameterizedPreparedStatementSetter.class));
        verifyNoInteractions(outboxPort);
    }

    @Test
    void new_adjustment_on_existing_final_price_increments_revision_and_emits_outbox() throws Exception {
        stubQueries(new PriceRow(1, "FINAL", "100"), null);

        adapter.upsertAdjustments(List.of(adjustment(TRADE_DATE.plusDays(1), "95")));

        verifyRevisionIncrementedAndEventEmitted(2);
    }

    @Test
    void changed_adjustment_fields_with_same_or_newer_as_of_increment_revision_and_emit_outbox() throws Exception {
        stubQueries(new PriceRow(2, "FINAL", "100"), new AdjustmentRow(TRADE_DATE.plusDays(2), "100", "KIS:ADJ"));

        adapter.upsertAdjustments(List.of(adjustment(TRADE_DATE.plusDays(2), "95")));

        verifyRevisionIncrementedAndEventEmitted(3);
    }

    @Test
    void changed_open_high_low_or_source_with_same_adjusted_close_also_increments_revision() throws Exception {
        stubQueries(new PriceRow(2, "FINAL", "100"), new AdjustmentRow(TRADE_DATE.plusDays(2), "100", "KIS:ADJ"));

        StockPriceAdjustment changedSource = StockPriceAdjustment.of(stock, TRADE_DATE, QUOTE_SCOPE,
                TRADE_DATE.plusDays(2), new BigDecimal("90"), new BigDecimal("110"), new BigDecimal("85"),
                new BigDecimal("100"), "KIS:ADJ:V2");
        adapter.upsertAdjustments(List.of(changedSource));

        verifyRevisionIncrementedAndEventEmitted(3);
    }

    @Test
    void identical_adjustment_values_even_with_different_scale_or_newer_as_of_are_idempotent() {
        stubQueries(new PriceRow(2, "FINAL", "100"), new AdjustmentRow(TRADE_DATE.plusDays(2), "95", "KIS:ADJ"));

        adapter.upsertAdjustments(List.of(adjustment(TRADE_DATE.plusDays(5), "95.0000")));

        verifyAdjustmentBatchOnly();
        verifyNoInteractions(outboxPort);
    }

    @Test
    void older_adjustment_as_of_does_not_increment_revision_or_emit_outbox() {
        stubQueries(new PriceRow(2, "FINAL", "100"), new AdjustmentRow(TRADE_DATE.plusDays(5), "95", "KIS:ADJ"));

        adapter.upsertAdjustments(List.of(adjustment(TRADE_DATE.plusDays(3), "50")));

        verifyAdjustmentBatchOnly();
        verifyNoInteractions(outboxPort);
    }

    @Test
    void upsert_observations_emits_single_event_when_both_final_raw_and_adjustment_change() throws Exception {
        stubQueries(new PriceRow(1, "FINAL", "100"), new AdjustmentRow(TRADE_DATE.plusDays(1), "100", "KIS:ADJ"));

        adapter.upsertObservations(List.of(finalPrice("101")), List.of(adjustment(TRADE_DATE.plusDays(2), "95")));

        verify(jdbc, never()).batchUpdate(org.mockito.ArgumentMatchers.contains("UPDATE stock_price_daily"),
                any(Collection.class), anyInt(), any(ParameterizedPreparedStatementSetter.class));
        ArgumentCaptor<OutboxEvent> captor = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(outboxPort, times(1)).save(captor.capture());
        MarketDataRevisionEvent event = objectMapper.readValue(captor.getValue().getPayload(), MarketDataRevisionEvent.class);
        assertThat(event).isEqualTo(MarketDataRevisionEvent.stock(STOCK_ID, TRADE_DATE, QUOTE_SCOPE, 2));
    }

    @Test
    void upsert_observations_increments_once_when_final_raw_is_unchanged_and_adjustment_changes() throws Exception {
        stubQueries(new PriceRow(1, "FINAL", "100"), new AdjustmentRow(TRADE_DATE.plusDays(1), "100", "KIS:ADJ"));

        adapter.upsertObservations(List.of(finalPrice("100.0000")), List.of(adjustment(TRADE_DATE.plusDays(2), "50")));

        verifyRevisionIncrementedAndEventEmitted(2);
    }

    @Test
    void upsert_observations_with_brand_new_final_or_provisional_promotion_emits_no_outbox_event() {
        stubQueries(null, null);
        adapter.upsertObservations(List.of(finalPrice("100")), List.of(adjustment(TRADE_DATE.plusDays(1), "100")));

        stubQueries(new PriceRow(1, "PROVISIONAL", "100"), new AdjustmentRow(TRADE_DATE.plusDays(1), "100", "KIS:ADJ"));
        adapter.upsertObservations(List.of(finalPrice("100")), List.of(adjustment(TRADE_DATE.plusDays(2), "50")));

        verify(jdbc, never()).batchUpdate(org.mockito.ArgumentMatchers.contains("UPDATE stock_price_daily"),
                any(Collection.class), anyInt(), any(ParameterizedPreparedStatementSetter.class));
        verifyNoInteractions(outboxPort);
    }

    @Test
    void multi_chunk_advisory_locks_enforce_c_collation_and_ordered_subquery_boundary() throws Exception {
        stubQueries(null, null);
        List<StockPriceAdjustment> adjustments = new ArrayList<>(502);
        // Include stockId=10 and stockId=109 so ASCII/C collation ('9' < ':') puts "109:..." before "10:..."
        for (long id = 100L; id < 600L; id++) {
            Stock chunkStock = mock(Stock.class);
            when(chunkStock.getId()).thenReturn(id);
            adjustments.add(adjustmentForStock(chunkStock, TRADE_DATE.plusDays(1), "95"));
        }
        Stock stock10 = mock(Stock.class);
        when(stock10.getId()).thenReturn(10L);
        adjustments.add(adjustmentForStock(stock10, TRADE_DATE.plusDays(1), "95"));
        Stock stock999 = mock(Stock.class);
        when(stock999.getId()).thenReturn(999L);
        adjustments.add(adjustmentForStock(stock999, TRADE_DATE.plusDays(1), "95"));

        adapter.upsertAdjustments(adjustments);

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<PreparedStatementSetter> setterCaptor = ArgumentCaptor.forClass(PreparedStatementSetter.class);
        verify(jdbc, times(6)).query(sqlCaptor.capture(), setterCaptor.capture(), any(ResultSetExtractor.class));

        List<String> lockSqls = new ArrayList<>();
        List<List<String>> boundLockKeysPerChunk = new ArrayList<>();
        for (int i = 0; i < sqlCaptor.getAllValues().size(); i++) {
            String sql = sqlCaptor.getAllValues().get(i);
            if (!sql.contains("pg_advisory_xact_lock")) continue;
            lockSqls.add(sql);
            PreparedStatement ps = mock(PreparedStatement.class);
            setterCaptor.getAllValues().get(i).setValues(ps);
            ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
            verify(ps, org.mockito.Mockito.atLeastOnce()).setString(anyInt(), keyCaptor.capture());
            boundLockKeysPerChunk.add(keyCaptor.getAllValues());
        }

        assertThat(lockSqls).hasSize(2);
        assertThat(lockSqls).allSatisfy(sql -> assertThat(sql)
                .contains("ORDER BY keys.lock_key COLLATE \"C\"")
                .contains("OFFSET 0"));
        assertThat(boundLockKeysPerChunk.get(0)).hasSize(500);
        assertThat(boundLockKeysPerChunk.get(0).getFirst()).startsWith("100:");
        assertThat(boundLockKeysPerChunk.get(0)).containsSubsequence(
                "109:" + TRADE_DATE + ":" + QUOTE_SCOPE,
                "10:" + TRADE_DATE + ":" + QUOTE_SCOPE,
                "110:" + TRADE_DATE + ":" + QUOTE_SCOPE);
        assertThat(boundLockKeysPerChunk.get(1)).containsExactly(
                "599:" + TRADE_DATE + ":" + QUOTE_SCOPE,
                "999:" + TRADE_DATE + ":" + QUOTE_SCOPE);
    }

    private void verifyAdjustmentBatchOnly() {
        verify(jdbc).batchUpdate(org.mockito.ArgumentMatchers.contains("INSERT INTO stock_price_adjustment"),
                any(Collection.class), anyInt(), any(ParameterizedPreparedStatementSetter.class));
        verify(jdbc, never()).batchUpdate(org.mockito.ArgumentMatchers.contains("UPDATE stock_price_daily"),
                any(Collection.class), anyInt(), any(ParameterizedPreparedStatementSetter.class));
    }

    private void verifyRevisionIncrementedAndEventEmitted(int expectedRevision) throws Exception {
        verify(jdbc).batchUpdate(org.mockito.ArgumentMatchers.contains("UPDATE stock_price_daily"),
                any(Collection.class), anyInt(), any(ParameterizedPreparedStatementSetter.class));
        ArgumentCaptor<OutboxEvent> captor = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(outboxPort, times(1)).save(captor.capture());
        assertThat(captor.getValue().getTopic()).isEqualTo(KafkaTopicConfig.MARKET_DATA_REVISION_TOPIC);
        MarketDataRevisionEvent event = objectMapper.readValue(captor.getValue().getPayload(), MarketDataRevisionEvent.class);
        assertThat(event).isEqualTo(MarketDataRevisionEvent.stock(STOCK_ID, TRADE_DATE, QUOTE_SCOPE, expectedRevision));
    }

    @SuppressWarnings("unchecked")
    private void stubQueries(PriceRow priceRow, AdjustmentRow adjustmentRow) {
        when(jdbc.query(anyString(), any(PreparedStatementSetter.class), any(ResultSetExtractor.class)))
                .thenAnswer(invocation -> {
                    String sql = invocation.getArgument(0);
                    ResultSetExtractor<?> extractor = invocation.getArgument(2);
                    ResultSet rs = mock(ResultSet.class);
                    if (sql.contains("pg_advisory_xact_lock")) {
                        when(rs.next()).thenReturn(true, false);
                    } else if (sql.contains("FROM") && sql.contains("stock_price_daily")) {
                        if (priceRow == null) {
                            when(rs.next()).thenReturn(false);
                        } else {
                            when(rs.next()).thenReturn(true, false);
                            when(rs.getLong("stock_id")).thenReturn(STOCK_ID);
                            when(rs.getObject("trade_date", LocalDate.class)).thenReturn(TRADE_DATE);
                            when(rs.getString("quote_scope")).thenReturn(QUOTE_SCOPE);
                            when(rs.getLong("volume")).thenReturn(1L);
                            when(rs.wasNull()).thenReturn(false);
                            when(rs.getInt("revision")).thenReturn(priceRow.revision());
                            when(rs.getString("data_status")).thenReturn(priceRow.status());
                            when(rs.getBigDecimal("open_price")).thenReturn(new BigDecimal("100"));
                            when(rs.getBigDecimal("high_price")).thenReturn(new BigDecimal("110"));
                            when(rs.getBigDecimal("low_price")).thenReturn(new BigDecimal("90"));
                            when(rs.getBigDecimal("close_price")).thenReturn(new BigDecimal(priceRow.closePrice()));
                            when(rs.getBigDecimal("trading_amount")).thenReturn(new BigDecimal("1000"));
                            when(rs.getString("source")).thenReturn("KIS:RAW");
                        }
                    } else if (sql.contains("FROM") && sql.contains("stock_price_adjustment")) {
                        if (adjustmentRow == null) {
                            when(rs.next()).thenReturn(false);
                        } else {
                            when(rs.next()).thenReturn(true, false);
                            when(rs.getLong("stock_id")).thenReturn(STOCK_ID);
                            when(rs.getObject("trade_date", LocalDate.class)).thenReturn(TRADE_DATE);
                            when(rs.getString("quote_scope")).thenReturn(QUOTE_SCOPE);
                            when(rs.getString("adjustment_basis")).thenReturn("PROVIDER_ADJUSTED");
                            when(rs.getObject("adjustment_as_of", LocalDate.class)).thenReturn(adjustmentRow.asOf());
                            when(rs.getBigDecimal("open_price")).thenReturn(new BigDecimal("90"));
                            when(rs.getBigDecimal("high_price")).thenReturn(new BigDecimal("110"));
                            when(rs.getBigDecimal("low_price")).thenReturn(new BigDecimal("85"));
                            when(rs.getBigDecimal("adjusted_close")).thenReturn(new BigDecimal(adjustmentRow.adjustedClose()));
                            when(rs.getString("source")).thenReturn(adjustmentRow.source());
                        }
                    }
                    return extractor.extractData(rs);
                });
    }

    private EodStockPrice finalPrice(String close) {
        return EodStockPrice.of(stock, TRADE_DATE, QUOTE_SCOPE, new BigDecimal("100"), new BigDecimal("110"),
                new BigDecimal("90"), new BigDecimal(close), 1L, new BigDecimal("1000"),
                "KIS:RAW", "FINAL");
    }

    private StockPriceAdjustment adjustment(LocalDate asOf, String adjustedClose) {
        return adjustmentForStock(stock, asOf, adjustedClose);
    }

    private StockPriceAdjustment adjustmentForStock(Stock targetStock, LocalDate asOf, String adjustedClose) {
        return StockPriceAdjustment.of(targetStock, TRADE_DATE, QUOTE_SCOPE, asOf,
                new BigDecimal("90"), new BigDecimal("110"), new BigDecimal("85"),
                new BigDecimal(adjustedClose), "KIS:ADJ");
    }

    private record PriceRow(int revision, String status, String closePrice) {}

    private record AdjustmentRow(LocalDate asOf, String adjustedClose, String source) {}
}
