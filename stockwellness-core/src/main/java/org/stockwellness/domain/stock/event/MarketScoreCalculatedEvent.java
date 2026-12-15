package org.stockwellness.domain.stock.event;

import java.time.LocalDate;
import java.util.List;

public record MarketScoreCalculatedEvent(
        String eventKey,
        LocalDate baseDate,
        String marketType,
        long marketSeriesId,
        int overallScore,
        String inputManifest,
        List<SectorScore> sectorScores
) {
    public MarketScoreCalculatedEvent {
        if (baseDate == null || marketType == null || marketType.isBlank()
                || marketSeriesId <= 0 || overallScore < 0 || overallScore > 100
                || inputManifest == null || inputManifest.isBlank()
                || sectorScores == null || sectorScores.isEmpty()) {
            throw new IllegalArgumentException("Invalid market score calculated event");
        }
        String expectedKey = keyFor(marketType, baseDate);
        if (eventKey == null || eventKey.isBlank()) {
            eventKey = expectedKey;
        }
        if (!eventKey.equals(expectedKey)) {
            throw new IllegalArgumentException("Market score event key does not match marketType and baseDate");
        }
        sectorScores = List.copyOf(sectorScores);
    }

    public static MarketScoreCalculatedEvent of(
            LocalDate baseDate,
            String marketType,
            long marketSeriesId,
            int overallScore,
            String inputManifest,
            List<SectorScore> sectorScores
    ) {
        return new MarketScoreCalculatedEvent(
                keyFor(marketType, baseDate),
                baseDate,
                marketType,
                marketSeriesId,
                overallScore,
                inputManifest,
                sectorScores
        );
    }

    public static String keyFor(String marketType, LocalDate baseDate) {
        return marketType + ":" + baseDate;
    }

    public record SectorScore(
            long seriesId,
            String code,
            String name,
            int score,
            String inputManifest
    ) {
        public SectorScore {
            if (seriesId <= 0 || code == null || code.isBlank() || name == null || name.isBlank()
                    || score < 0 || score > 100 || inputManifest == null || inputManifest.isBlank()) {
                throw new IllegalArgumentException("Invalid sector score entry");
            }
        }
    }
}
