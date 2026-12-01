package org.stockwellness.adapter.in.kafka.insight;

import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.annotation.DltHandler;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.annotation.RetryableTopic;
import org.stockwellness.application.service.insight.WeatherInsightService;
import org.stockwellness.config.KafkaTopicConfig;
import org.stockwellness.domain.stock.event.MarketScoreCalculatedEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class WeatherEventConsumerTest {

    @Mock
    private WeatherInsightService weatherInsightService;

    @Test
    @DisplayName("시장 점수 이벤트 처리 실패 시 예외를 그대로 전파해 재시도와 DLT로 넘긴다")
    void propagatesFailureForRetryAndDlt() {
        WeatherEventConsumer consumer = new WeatherEventConsumer(weatherInsightService);
        MarketScoreCalculatedEvent event = MarketScoreCalculatedEvent.of(
                LocalDate.of(2026, 11, 18),
                "KOSPI",
                1L,
                70,
                "{\"kind\":\"MARKET_WEATHER\"}",
                List.of(new MarketScoreCalculatedEvent.SectorScore(
                        2L, "0002", "전기전자", 80, "{\"kind\":\"SECTOR_WEATHER\"}"))
        );
        RuntimeException failure = new IllegalStateException("provider unavailable");
        doThrow(failure).when(weatherInsightService).generateInsights(event);

        assertThatThrownBy(() -> consumer.consume(event))
                .isSameAs(failure);
        verify(weatherInsightService).generateInsights(event);
    }

    @Test
    @DisplayName("시장 점수 이벤트는 1초와 2초 간격으로 총 3회 처리한 뒤 DLT로 보낸다")
    void retryPolicyUsesThreeAttemptsAndDlt() throws Exception {
        var consumeMethod = WeatherEventConsumer.class.getMethod("consume", MarketScoreCalculatedEvent.class);
        RetryableTopic retryableTopic = consumeMethod.getAnnotation(RetryableTopic.class);
        KafkaListener kafkaListener = consumeMethod.getAnnotation(KafkaListener.class);

        assertThat(retryableTopic).isNotNull();
        assertThat(retryableTopic.attempts()).isEqualTo("3");
        assertThat(retryableTopic.backoff().delay()).isEqualTo(1_000L);
        assertThat(retryableTopic.backoff().multiplier()).isEqualTo(2.0);
        assertThat(retryableTopic.kafkaTemplate()).isEqualTo("kafkaTemplate");
        assertThat(retryableTopic.dltTopicSuffix()).isEqualTo("-dlt");
        assertThat(kafkaListener).isNotNull();
        assertThat(kafkaListener.topics()).containsExactly(KafkaTopicConfig.MARKET_SCORE_CALCULATED_TOPIC);
        assertThat(kafkaListener.groupId())
                .isEqualTo("${spring.kafka.consumer.market-weather-insight-group-id:stockwellness-insight-group}");
        assertThat(WeatherEventConsumer.class
                .getMethod("handleDlt", MarketScoreCalculatedEvent.class)
                .isAnnotationPresent(DltHandler.class))
                .isTrue();
    }
}
