package org.stockwellness.application.service.insight;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.stockwellness.application.port.out.stock.IndexDailyReadPort;
import org.stockwellness.application.port.out.stock.IndexDailyReadPort.MarketWeatherSnapshotInput;
import org.stockwellness.application.port.out.stock.IndexDailyReadPort.SectorWeatherSnapshotInput;
import org.stockwellness.domain.stock.event.MarketScoreCalculatedEvent;

@Component
@RequiredArgsConstructor
public class MarketWeatherSnapshotAssembler {
    public static final List<String> SUPPORTED_KR_MARKETS = List.of("KOSPI", "KOSDAQ");

    private final IndexDailyReadPort indexDailyReadPort;
    private final ObjectMapper objectMapper;

    public static String publicCodeFor(String marketType) {
        if (marketType == null) {
            return null;
        }
        return switch (marketType) {
            case "KOSPI" -> "0001";
            case "KOSDAQ" -> "1001";
            default -> null;
        };
    }

    public static int calculateOverallScore(List<Integer> sectorScores) {
        if (sectorScores == null || sectorScores.isEmpty()) {
            throw new IllegalArgumentException("Sector scores are required to calculate overall market weather score");
        }
        BigDecimal sum = sectorScores.stream()
                .map(BigDecimal::valueOf)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return sum.divide(BigDecimal.valueOf(sectorScores.size()), 0, RoundingMode.HALF_UP).intValueExact();
    }

    public Optional<MarketWeatherSnapshot> loadCompleteSnapshot(String marketType, LocalDate tradeDate) {
        String publicCode = publicCodeFor(marketType);
        if (publicCode == null || tradeDate == null) {
            return Optional.empty();
        }
        Optional<MarketWeatherSnapshotInput> marketOpt = indexDailyReadPort.finalMarketWeather(publicCode, tradeDate);
        if (marketOpt.isEmpty()) {
            return Optional.empty();
        }
        List<SectorWeatherSnapshotInput> sectorInputs = indexDailyReadPort.finalSectorWeatherDetails(publicCode, tradeDate);
        if (sectorInputs.isEmpty()) {
            return Optional.empty();
        }
        MarketWeatherSnapshotInput market = marketOpt.get();
        List<SectorSnapshot> sectors = sectorInputs.stream()
                .sorted(Comparator.comparing(SectorWeatherSnapshotInput::code)
                        .thenComparingLong(SectorWeatherSnapshotInput::seriesId))
                .map(sector -> toSectorSnapshot(tradeDate, sector))
                .toList();
        int overallScore = calculateOverallScore(sectors.stream().map(SectorSnapshot::score).toList());
        String marketInputManifest = buildMarketInputManifest(marketType, tradeDate, market, sectors, overallScore);
        return Optional.of(new MarketWeatherSnapshot(
                tradeDate,
                marketType,
                market.seriesId(),
                overallScore,
                marketInputManifest,
                sectors
        ));
    }

    private SectorSnapshot toSectorSnapshot(LocalDate tradeDate, SectorWeatherSnapshotInput sector) {
        int score = sector.score().intValue();
        String weatherManifestSha256 = manifestSha256(sector.inputManifest());
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("kind", "SECTOR_WEATHER");
        manifest.put("seriesId", sector.seriesId());
        manifest.put("sectorCode", sector.code());
        manifest.put("tradeDate", tradeDate.toString());
        manifest.put("score", score);
        manifest.put("scoreVersion", sector.scoreVersion());
        manifest.put("weatherManifestSha256", weatherManifestSha256);
        return new SectorSnapshot(
                sector.seriesId(),
                sector.code(),
                sector.name(),
                score,
                weatherManifestSha256,
                serializeJson(manifest, "Could not serialize sector weather AI input manifest")
        );
    }

    private String buildMarketInputManifest(
            String marketType,
            LocalDate tradeDate,
            MarketWeatherSnapshotInput market,
            List<SectorSnapshot> sectors,
            int overallScore
    ) {
        List<Map<String, Object>> sectorDigests = sectors.stream()
                .map(sector -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("seriesId", sector.seriesId());
                    item.put("code", sector.code());
                    item.put("score", sector.score());
                    item.put("weatherManifestSha256", sector.weatherManifestSha256());
                    return item;
                })
                .toList();
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("kind", "MARKET_WEATHER");
        manifest.put("marketType", marketType);
        manifest.put("marketSeriesId", market.seriesId());
        manifest.put("tradeDate", tradeDate.toString());
        manifest.put("overallScore", overallScore);
        manifest.put("marketScore", market.score().intValue());
        manifest.put("marketScoreVersion", market.scoreVersion());
        manifest.put("marketWeatherManifestSha256", manifestSha256(market.inputManifest()));
        manifest.put("sectors", sectorDigests);
        return serializeJson(manifest, "Could not serialize market weather AI input manifest");
    }

    private String manifestSha256(String json) {
        try {
            JsonNode canonical = canonicalize(objectMapper.readTree(json));
            byte[] bytes = objectMapper.writeValueAsBytes(canonical);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (JsonProcessingException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Could not hash index_weather input_manifest", ex);
        }
    }

    private JsonNode canonicalize(JsonNode node) {
        if (node == null || !node.isContainerNode()) {
            return node;
        }
        if (node.isObject()) {
            TreeMap<String, JsonNode> sorted = new TreeMap<>();
            node.fields().forEachRemaining(entry -> sorted.put(entry.getKey(), canonicalize(entry.getValue())));
            ObjectNode copy = objectMapper.createObjectNode();
            sorted.forEach(copy::set);
            return copy;
        }
        ArrayNode array = objectMapper.createArrayNode();
        node.forEach(item -> array.add(canonicalize(item)));
        return array;
    }

    private String serializeJson(Object value, String message) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException(message, ex);
        }
    }

    public record MarketWeatherSnapshot(
            LocalDate baseDate,
            String marketType,
            long marketSeriesId,
            int overallScore,
            String marketInputManifest,
            List<SectorSnapshot> sectors
    ) {
        public MarketScoreCalculatedEvent toEvent() {
            return MarketScoreCalculatedEvent.of(
                    baseDate,
                    marketType,
                    marketSeriesId,
                    overallScore,
                    marketInputManifest,
                    sectors.stream()
                            .map(s -> new MarketScoreCalculatedEvent.SectorScore(
                                    s.seriesId(), s.code(), s.name(), s.score(), s.inputManifest()))
                            .toList()
            );
        }
    }

    public record SectorSnapshot(
            long seriesId,
            String code,
            String name,
            int score,
            String weatherManifestSha256,
            String inputManifest
    ) {}
}
