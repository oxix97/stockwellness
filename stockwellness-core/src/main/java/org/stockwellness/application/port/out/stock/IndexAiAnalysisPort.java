package org.stockwellness.application.port.out.stock;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import java.util.Set;

public interface IndexAiAnalysisPort {
    String ANALYSIS_KIND_MARKET_WEATHER = "MARKET_WEATHER";
    String ANALYSIS_KIND_SECTOR_WEATHER = "SECTOR_WEATHER";

    void save(IndexAiAnalysisRecord record);

    Optional<String> findSucceededResult(long seriesId, LocalDate tradeDate, String analysisKind, String inputManifest);

    record IndexAiAnalysisRecord(
            long seriesId,
            LocalDate tradeDate,
            String analysisKind,
            String modelVersion,
            String promptVersion,
            String inputManifest,
            String resultJson,
            String status,
            Instant generatedAt
    ) {
        public IndexAiAnalysisRecord {
            if (seriesId <= 0 || tradeDate == null
                    || analysisKind == null || analysisKind.isBlank() || analysisKind.length() > 40
                    || modelVersion == null || modelVersion.isBlank() || modelVersion.length() > 100
                    || promptVersion == null || promptVersion.isBlank() || promptVersion.length() > 100
                    || inputManifest == null || inputManifest.isBlank()
                    || resultJson == null || resultJson.isBlank()
                    || !Set.of("SUCCEEDED", "FAILED").contains(status)
                    || generatedAt == null) {
                throw new IllegalArgumentException("Index AI analysis persistence data is required");
            }
        }
    }

    record MarketWeatherSummaryPayload(String summary) {}

    record SectorWeatherInsightPayload(String title, String insight) {}
}
