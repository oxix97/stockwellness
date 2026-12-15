package org.stockwellness.application.service.insight;

import java.time.LocalDate;
import java.util.Objects;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.stockwellness.application.port.in.batch.MarketWeatherEventPublishUseCase;
import org.stockwellness.application.port.out.outbox.OutboxPort;
import org.stockwellness.config.KafkaTopicConfig;
import org.stockwellness.domain.outbox.OutboxEvent;
import org.stockwellness.domain.stock.event.MarketScoreCalculatedEvent;

@Slf4j
@Service
@RequiredArgsConstructor
public class MarketWeatherOutboxService implements MarketWeatherEventPublishUseCase {

    private final MarketWeatherSnapshotAssembler snapshotAssembler;
    private final OutboxPort outboxPort;
    private final ObjectMapper objectMapper;

    @Override
    @Transactional
    public int publishIfCompleteAndCurrent(LocalDate targetDate) {
        Objects.requireNonNull(targetDate, "Target date is required");
        int publishedCount = 0;
        for (String marketType : MarketWeatherSnapshotAssembler.SUPPORTED_KR_MARKETS) {
            if (publishMarketIfCompleteAndCurrent(marketType, targetDate)) {
                publishedCount++;
            }
        }
        return publishedCount;
    }

    @Override
    @Transactional
    public boolean publishMarketIfCompleteAndCurrent(String marketType, LocalDate targetDate) {
        Objects.requireNonNull(targetDate, "Target date is required");
        if (MarketWeatherSnapshotAssembler.publicCodeFor(marketType) == null) {
            return false;
        }
        var snapshotOpt = snapshotAssembler.loadCompleteSnapshot(marketType, targetDate);
        if (snapshotOpt.isEmpty()) {
            log.info("Skipping market weather insight outbox publish: market={} targetDate={} is incomplete or stale",
                    marketType, targetDate);
            return false;
        }
        MarketScoreCalculatedEvent event = snapshotOpt.get().toEvent();
        String payload = serialize(event);
        String lockKey = KafkaTopicConfig.MARKET_SCORE_CALCULATED_TOPIC + "|" + event.eventKey();
        boolean saved = outboxPort.saveIfAbsent(
                OutboxEvent.create(KafkaTopicConfig.MARKET_SCORE_CALCULATED_TOPIC, payload),
                lockKey
        );
        if (saved) {
            log.info("Queued market weather insight outbox event: key={} score={} sectors={}",
                    event.eventKey(), event.overallScore(), event.sectorScores().size());
        } else {
            log.info("Skipped duplicate market weather insight outbox event: key={}", event.eventKey());
        }
        return saved;
    }

    private String serialize(MarketScoreCalculatedEvent event) {
        try {
            return objectMapper.writeValueAsString(event);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize MarketScoreCalculatedEvent", ex);
        }
    }
}
