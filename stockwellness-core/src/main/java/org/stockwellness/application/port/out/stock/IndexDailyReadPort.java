package org.stockwellness.application.port.out.stock;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.math.BigDecimal;

public interface IndexDailyReadPort {
    record SectorWeatherScore(String code, String name, BigDecimal score) {}

    record MarketWeatherSnapshotInput(long seriesId, BigDecimal score, String scoreVersion, String inputManifest) {}

    record SectorWeatherSnapshotInput(
            long seriesId,
            String code,
            String name,
            BigDecimal score,
            String scoreVersion,
            String inputManifest
    ) {}

    List<IndexPriceObservation> recentFinal(long seriesId, LocalDate asOf, int limit);

    List<IndexPriceObservation> recentFinal(String publicBenchmarkCode, LocalDate asOf, int limit);

    List<IndexPriceObservation> historyFinal(String publicBenchmarkCode, LocalDate start, LocalDate end);

    Optional<IndexPriceObservation> latestFinal(String publicBenchmarkCode, LocalDate asOf);

    List<LocalDate> finalDatesFrom(long seriesId, LocalDate startDate, int limit);

    Optional<BigDecimal> finalWeatherScore(String publicBenchmarkCode, LocalDate tradeDate);

    Optional<LocalDate> latestWeatherDate(String publicBenchmarkCode);

    List<SectorWeatherScore> finalSectorWeatherScores(String publicBenchmarkCode, LocalDate tradeDate);

    default Optional<MarketWeatherSnapshotInput> finalMarketWeather(String publicBenchmarkCode, LocalDate tradeDate) {
        return Optional.empty();
    }

    default List<SectorWeatherSnapshotInput> finalSectorWeatherDetails(String publicBenchmarkCode, LocalDate tradeDate) {
        return List.of();
    }

    default Optional<String> krMarketTypeForSeries(long seriesId) {
        return Optional.empty();
    }
}
