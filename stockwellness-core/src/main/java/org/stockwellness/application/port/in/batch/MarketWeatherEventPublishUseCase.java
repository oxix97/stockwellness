package org.stockwellness.application.port.in.batch;

import java.time.LocalDate;

public interface MarketWeatherEventPublishUseCase {
    int publishIfCompleteAndCurrent(LocalDate targetDate);

    default boolean publishMarketIfCompleteAndCurrent(String marketType, LocalDate targetDate) {
        return false;
    }
}
