package org.stockwellness.application.service.insight;

import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.stockwellness.application.port.in.insight.MarketWeatherUseCase;
import org.stockwellness.application.port.out.stock.IndexAiAnalysisPort;
import org.stockwellness.application.port.out.stock.IndexAiAnalysisPort.MarketWeatherSummaryPayload;
import org.stockwellness.application.port.out.stock.IndexAiAnalysisPort.SectorWeatherInsightPayload;
import org.stockwellness.application.port.out.stock.IndexDailyReadPort;
import org.stockwellness.application.service.insight.MarketWeatherSnapshotAssembler.MarketWeatherSnapshot;
import org.stockwellness.application.service.insight.MarketWeatherSnapshotAssembler.SectorSnapshot;
import org.stockwellness.application.service.insight.dto.MarketWeatherResponse;
import org.stockwellness.domain.stock.insight.WeatherState;

@Slf4j
@Service
@Transactional(readOnly = true)
public class MarketWeatherService implements MarketWeatherUseCase {
    private final IndexDailyReadPort indexDailyReadPort;
    private final IndexAiAnalysisPort indexAiAnalysisPort;
    private final MarketWeatherSnapshotAssembler snapshotAssembler;
    private final ObjectMapper objectMapper;

    public MarketWeatherService(IndexDailyReadPort indexDailyReadPort) {
        this(indexDailyReadPort, null, null, null);
    }

    @Autowired
    public MarketWeatherService(
            IndexDailyReadPort indexDailyReadPort,
            IndexAiAnalysisPort indexAiAnalysisPort,
            MarketWeatherSnapshotAssembler snapshotAssembler,
            ObjectMapper objectMapper
    ) {
        this.indexDailyReadPort = indexDailyReadPort;
        this.indexAiAnalysisPort = indexAiAnalysisPort;
        this.snapshotAssembler = snapshotAssembler;
        this.objectMapper = objectMapper;
    }

    @Override
    public Optional<MarketWeatherResponse> getLatestMarketWeather(String marketType) {
        String publicCode = MarketWeatherSnapshotAssembler.publicCodeFor(marketType);
        if (publicCode == null) {
            return Optional.empty();
        }

        return indexDailyReadPort.latestWeatherDate(publicCode).flatMap(date -> {
            if (indexAiAnalysisPort != null && snapshotAssembler != null && objectMapper != null) {
                return snapshotAssembler.loadCompleteSnapshot(marketType, date)
                        .map(snapshot -> buildEnrichedResponse(snapshot, date));
            }
            return buildQuantitativeOnlyResponse(marketType, publicCode, date);
        });
    }

    private MarketWeatherResponse buildEnrichedResponse(MarketWeatherSnapshot snapshot, LocalDate date) {
        List<MarketWeatherResponse.SectorWeatherDto> sectors = snapshot.sectors().stream()
                .map(sector -> toSectorDto(sector.code(), sector.name(), sector.score()))
                .toList();
        int value = snapshot.overallScore();
        WeatherState state = WeatherState.fromScore(value);

        List<MarketWeatherResponse.SectorWeatherDto> topSectors = topSectors(sectors);
        List<MarketWeatherResponse.SectorWeatherDto> bottomSectors = bottomSectors(sectors);

        String aiSummary = indexAiAnalysisPort.findSucceededResult(
                        snapshot.marketSeriesId(),
                        date,
                        IndexAiAnalysisPort.ANALYSIS_KIND_MARKET_WEATHER,
                        snapshot.marketInputManifest()
                )
                .flatMap(this::parseMarketSummary)
                .orElse(null);

        Map<String, SectorSnapshot> sectorSnapshotsByCode = snapshot.sectors().stream()
                .collect(Collectors.toMap(
                        SectorSnapshot::code,
                        Function.identity(),
                        (left, right) -> left
                ));
        topSectors = topSectors.stream()
                .map(sector -> enrichSectorInsight(sector, date, sectorSnapshotsByCode.get(sector.sectorCode())))
                .toList();

        return MarketWeatherResponse.builder()
                .baseDate(date)
                .marketType(snapshot.marketType())
                .weatherScore(value)
                .weatherState(state.getStateName())
                .weatherEmoji(state.getIconEmoji())
                .aiSummary(aiSummary)
                .topSectors(topSectors)
                .bottomSectors(bottomSectors)
                .build();
    }

    private Optional<MarketWeatherResponse> buildQuantitativeOnlyResponse(
            String marketType,
            String publicCode,
            LocalDate date
    ) {
        List<MarketWeatherResponse.SectorWeatherDto> sectors = indexDailyReadPort
                .finalSectorWeatherScores(publicCode, date).stream()
                .map(sector -> toSectorDto(sector.code(), sector.name(), sector.score().intValue()))
                .toList();
        if (sectors.isEmpty()) {
            return Optional.empty();
        }
        int value = MarketWeatherSnapshotAssembler.calculateOverallScore(
                sectors.stream().map(MarketWeatherResponse.SectorWeatherDto::score).toList());
        WeatherState state = WeatherState.fromScore(value);
        return Optional.of(MarketWeatherResponse.builder()
                .baseDate(date)
                .marketType(marketType)
                .weatherScore(value)
                .weatherState(state.getStateName())
                .weatherEmoji(state.getIconEmoji())
                .topSectors(topSectors(sectors))
                .bottomSectors(bottomSectors(sectors))
                .build());
    }

    private static MarketWeatherResponse.SectorWeatherDto toSectorDto(String code, String name, int score) {
        WeatherState sectorState = WeatherState.fromScore(score);
        return MarketWeatherResponse.SectorWeatherDto.builder()
                .sectorCode(code)
                .sectorName(name)
                .score(score)
                .state(sectorState.getStateName())
                .emoji(sectorState.getIconEmoji())
                .build();
    }

    private static List<MarketWeatherResponse.SectorWeatherDto> topSectors(
            List<MarketWeatherResponse.SectorWeatherDto> sectors
    ) {
        Comparator<MarketWeatherResponse.SectorWeatherDto> highestFirst =
                Comparator.comparingInt(MarketWeatherResponse.SectorWeatherDto::score)
                        .reversed()
                        .thenComparing(MarketWeatherResponse.SectorWeatherDto::sectorCode);
        return sectors.stream().sorted(highestFirst).limit(3).toList();
    }

    private static List<MarketWeatherResponse.SectorWeatherDto> bottomSectors(
            List<MarketWeatherResponse.SectorWeatherDto> sectors
    ) {
        Comparator<MarketWeatherResponse.SectorWeatherDto> lowestFirst =
                Comparator.comparingInt(MarketWeatherResponse.SectorWeatherDto::score)
                        .thenComparing(MarketWeatherResponse.SectorWeatherDto::sectorCode);
        return sectors.stream().sorted(lowestFirst).limit(3).toList();
    }

    private MarketWeatherResponse.SectorWeatherDto enrichSectorInsight(
            MarketWeatherResponse.SectorWeatherDto sector,
            LocalDate date,
            SectorSnapshot snapshot
    ) {
        if (snapshot == null) {
            return sector;
        }
        Optional<SectorWeatherInsightPayload> insightOpt = indexAiAnalysisPort.findSucceededResult(
                        snapshot.seriesId(),
                        date,
                        IndexAiAnalysisPort.ANALYSIS_KIND_SECTOR_WEATHER,
                        snapshot.inputManifest()
                )
                .flatMap(this::parseSectorInsight);
        if (insightOpt.isEmpty()) {
            return sector;
        }
        SectorWeatherInsightPayload insight = insightOpt.get();
        return MarketWeatherResponse.SectorWeatherDto.builder()
                .sectorCode(sector.sectorCode())
                .sectorName(sector.sectorName())
                .score(sector.score())
                .state(sector.state())
                .emoji(sector.emoji())
                .aiTitle(insight.title())
                .aiInsight(insight.insight())
                .build();
    }

    private Optional<String> parseMarketSummary(String json) {
        try {
            MarketWeatherSummaryPayload payload = objectMapper.readValue(json, MarketWeatherSummaryPayload.class);
            if (payload == null || payload.summary() == null || payload.summary().isBlank()) {
                return Optional.empty();
            }
            return Optional.of(payload.summary());
        } catch (JsonProcessingException ex) {
            log.warn("Ignoring malformed market weather AI payload: {}", ex.getMessage());
            return Optional.empty();
        }
    }

    private Optional<SectorWeatherInsightPayload> parseSectorInsight(String json) {
        try {
            SectorWeatherInsightPayload payload = objectMapper.readValue(json, SectorWeatherInsightPayload.class);
            if (payload == null || payload.title() == null || payload.title().isBlank()
                    || payload.insight() == null || payload.insight().isBlank()) {
                return Optional.empty();
            }
            return Optional.of(payload);
        } catch (JsonProcessingException ex) {
            log.warn("Ignoring malformed sector weather AI payload: {}", ex.getMessage());
            return Optional.empty();
        }
    }
}
