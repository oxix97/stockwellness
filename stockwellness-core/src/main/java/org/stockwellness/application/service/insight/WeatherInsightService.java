package org.stockwellness.application.service.insight;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.stockwellness.application.port.out.external.SearchApiPort;
import org.stockwellness.application.port.out.sector.WeatherInsightPort;
import org.stockwellness.application.port.out.stock.IndexAiAnalysisPort;
import org.stockwellness.application.port.out.stock.IndexAiAnalysisPort.IndexAiAnalysisRecord;
import org.stockwellness.application.port.out.stock.IndexAiAnalysisPort.MarketWeatherSummaryPayload;
import org.stockwellness.application.port.out.stock.IndexAiAnalysisPort.SectorWeatherInsightPayload;
import org.stockwellness.application.service.insight.MarketWeatherSnapshotAssembler.MarketWeatherSnapshot;
import org.stockwellness.domain.stock.event.MarketScoreCalculatedEvent;
import org.stockwellness.domain.stock.event.MarketScoreCalculatedEvent.SectorScore;

@Slf4j
@Service
public class WeatherInsightService {

    private static final String MARKET_PROMPT_VERSION = "market-weather-v1";
    private static final String SECTOR_PROMPT_VERSION = "sector-weather-v1";
    private static final int TOP_SECTOR_LIMIT = 3;

    private final SearchApiPort searchApiPort;
    private final WeatherInsightPort weatherInsightPort;
    private final IndexAiAnalysisPort indexAiAnalysisPort;
    private final ObjectMapper objectMapper;
    private final MarketWeatherSnapshotAssembler snapshotAssembler;
    private final TransactionTemplate transactionTemplate;

    @Value("${spring.ai.openai.chat.options.model:gpt-4o-mini}")
    private String modelVersion = "gpt-4o-mini";

    public WeatherInsightService(
            SearchApiPort searchApiPort,
            WeatherInsightPort weatherInsightPort,
            IndexAiAnalysisPort indexAiAnalysisPort,
            ObjectMapper objectMapper
    ) {
        this(searchApiPort, weatherInsightPort, indexAiAnalysisPort, objectMapper, null, null);
    }

    @Autowired
    public WeatherInsightService(
            SearchApiPort searchApiPort,
            WeatherInsightPort weatherInsightPort,
            IndexAiAnalysisPort indexAiAnalysisPort,
            ObjectMapper objectMapper,
            MarketWeatherSnapshotAssembler snapshotAssembler,
            PlatformTransactionManager transactionManager
    ) {
        this.searchApiPort = searchApiPort;
        this.weatherInsightPort = weatherInsightPort;
        this.indexAiAnalysisPort = indexAiAnalysisPort;
        this.objectMapper = objectMapper;
        this.snapshotAssembler = snapshotAssembler;
        this.transactionTemplate = transactionManager != null ? new TransactionTemplate(transactionManager) : null;
    }

    public void generateInsights(MarketScoreCalculatedEvent event) {
        Objects.requireNonNull(event, "Market score calculated event is required");
        List<SectorScore> topSectors = event.sectorScores().stream()
                .sorted(Comparator.comparingInt(SectorScore::score).reversed()
                        .thenComparing(SectorScore::code))
                .limit(TOP_SECTOR_LIMIT)
                .toList();

        if (isStaleEvent(event)) {
            log.info("Skipping stale market weather AI event: key={}", event.eventKey());
            return;
        }
        if (isAlreadySucceeded(event, topSectors)) {
            log.info("Skipping already succeeded market weather AI event: key={}", event.eventKey());
            return;
        }

        log.info("Generating canonical market weather AI insights: market={} baseDate={} score={} sectors={}",
                event.marketType(), event.baseDate(), event.overallScore(), event.sectorScores().size());

        // Execute external Tavily/OpenAI calls outside any DB transaction.
        String marketNews = sanitizeNews(
                searchApiPort.searchFinancialNews(event.marketType() + " 시장 현황 및 주요 경제 지표"));
        String summary = weatherInsightPort.generateMarketWeatherSummary(
                event.overallScore(), event.marketType(), marketNews);
        if (summary == null || summary.isBlank()) {
            throw new IllegalStateException("Generated market weather summary must not be blank");
        }

        List<GeneratedSectorInsight> generatedSectors = new ArrayList<>(topSectors.size());
        for (SectorScore sector : topSectors) {
            String sectorNews = sanitizeNews(
                    searchApiPort.searchFinancialNews(sector.name() + " 업종 최근 동향"));
            WeatherInsightPort.SectorWeatherInsight insight = weatherInsightPort.generateSectorWeatherInsight(
                    sector.name(), sector.score(), sectorNews);
            if (insight == null || insight.title() == null || insight.title().isBlank()
                    || insight.insight() == null || insight.insight().isBlank()) {
                throw new IllegalStateException("Generated sector weather insight must not be blank");
            }
            generatedSectors.add(new GeneratedSectorInsight(sector, insight));
        }

        Runnable persist = () -> persistIfStillCurrent(event, summary, generatedSectors);
        if (transactionTemplate != null) {
            transactionTemplate.executeWithoutResult(status -> persist.run());
        } else {
            persist.run();
        }
    }

    private void persistIfStillCurrent(
            MarketScoreCalculatedEvent event,
            String summary,
            List<GeneratedSectorInsight> generatedSectors
    ) {
        if (isStaleEvent(event)) {
            log.info("Skipping stale market weather AI save after revision: key={}", event.eventKey());
            return;
        }
        Instant generatedAt = Instant.now();
        String configuredModel = configuredModelVersion();
        indexAiAnalysisPort.save(new IndexAiAnalysisRecord(
                event.marketSeriesId(),
                event.baseDate(),
                IndexAiAnalysisPort.ANALYSIS_KIND_MARKET_WEATHER,
                configuredModel,
                MARKET_PROMPT_VERSION,
                event.inputManifest(),
                serialize(new MarketWeatherSummaryPayload(summary)),
                "SUCCEEDED",
                generatedAt
        ));
        for (GeneratedSectorInsight generated : generatedSectors) {
            SectorScore sector = generated.sector();
            WeatherInsightPort.SectorWeatherInsight insight = generated.insight();
            indexAiAnalysisPort.save(new IndexAiAnalysisRecord(
                    sector.seriesId(),
                    event.baseDate(),
                    IndexAiAnalysisPort.ANALYSIS_KIND_SECTOR_WEATHER,
                    configuredModel,
                    SECTOR_PROMPT_VERSION,
                    sector.inputManifest(),
                    serialize(new SectorWeatherInsightPayload(insight.title(), insight.insight())),
                    "SUCCEEDED",
                    generatedAt
            ));
        }
    }

    private boolean isStaleEvent(MarketScoreCalculatedEvent event) {
        if (snapshotAssembler == null) {
            return false;
        }
        Optional<MarketWeatherSnapshot> current = snapshotAssembler.loadCompleteSnapshot(
                event.marketType(), event.baseDate());
        return current.isEmpty() || !current.get().marketInputManifest().equals(event.inputManifest());
    }

    private boolean isAlreadySucceeded(MarketScoreCalculatedEvent event, List<SectorScore> topSectors) {
        boolean marketExists = indexAiAnalysisPort.findSucceededResult(
                event.marketSeriesId(),
                event.baseDate(),
                IndexAiAnalysisPort.ANALYSIS_KIND_MARKET_WEATHER,
                event.inputManifest()
        ).isPresent();
        if (!marketExists) {
            return false;
        }
        for (SectorScore sector : topSectors) {
            boolean sectorExists = indexAiAnalysisPort.findSucceededResult(
                    sector.seriesId(),
                    event.baseDate(),
                    IndexAiAnalysisPort.ANALYSIS_KIND_SECTOR_WEATHER,
                    sector.inputManifest()
            ).isPresent();
            if (!sectorExists) {
                return false;
            }
        }
        return true;
    }

    private String configuredModelVersion() {
        return modelVersion == null || modelVersion.isBlank() ? "gpt-4o-mini" : modelVersion;
    }

    private static String sanitizeNews(String newsContext) {
        return newsContext == null ? "" : newsContext;
    }

    private String serialize(Object payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize index AI analysis result", ex);
        }
    }

    private record GeneratedSectorInsight(
            SectorScore sector,
            WeatherInsightPort.SectorWeatherInsight insight
    ) {}
}
