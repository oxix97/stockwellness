package org.stockwellness.adapter.out.persistence.stock;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.Optional;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.stockwellness.application.port.out.stock.IndexAiAnalysisPort;

@Component
@RequiredArgsConstructor
public class IndexAiAnalysisAdapter implements IndexAiAnalysisPort {

    private static final String CANONICAL_JSONB = "SELECT (?::jsonb)::text";
    private static final String ADVISORY_LOCK = "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))";
    private static final String UPDATE_EXISTING = """
            UPDATE index_ai_analysis
               SET model_version = ?, prompt_version = ?, result = ?::jsonb, status = ?, generated_at = ?
             WHERE series_id = ? AND trade_date = ? AND analysis_kind = ?
               AND input_manifest = ?::jsonb
            """;
    private static final String INSERT = """
            INSERT INTO index_ai_analysis
                (series_id, trade_date, analysis_kind, model_version, prompt_version,
                 input_manifest, result, status, generated_at)
            VALUES (?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?)
            """;
    private static final String FIND_LATEST_SUCCEEDED = """
            SELECT result::text
            FROM index_ai_analysis
            WHERE series_id = ?
              AND trade_date = ?
              AND analysis_kind = ?
              AND status = 'SUCCEEDED'
              AND input_manifest = ?::jsonb
            ORDER BY generated_at DESC, id DESC
            LIMIT 1
            """;

    private final JdbcTemplate jdbc;

    @Override
    @Transactional
    public void save(IndexAiAnalysisRecord record) {
        String canonicalManifest = jdbc.queryForObject(CANONICAL_JSONB, String.class, record.inputManifest());
        String lockKey = record.seriesId() + "|" + record.tradeDate() + "|" + record.analysisKind() + "|"
                + canonicalManifest;
        jdbc.query(ADVISORY_LOCK, rs -> {}, lockKey);

        Timestamp generatedAt = Timestamp.from(record.generatedAt());
        Date tradeDate = Date.valueOf(record.tradeDate());
        int updated = jdbc.update(
                UPDATE_EXISTING,
                record.modelVersion(),
                record.promptVersion(),
                record.resultJson(),
                record.status(),
                generatedAt,
                record.seriesId(),
                tradeDate,
                record.analysisKind(),
                record.inputManifest()
        );
        if (updated == 0) {
            jdbc.update(
                    INSERT,
                    record.seriesId(),
                    tradeDate,
                    record.analysisKind(),
                    record.modelVersion(),
                    record.promptVersion(),
                    record.inputManifest(),
                    record.resultJson(),
                    record.status(),
                    generatedAt
            );
        }
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<String> findSucceededResult(
            long seriesId,
            LocalDate tradeDate,
            String analysisKind,
            String inputManifest
    ) {
        if (seriesId <= 0 || tradeDate == null || analysisKind == null || analysisKind.isBlank()
                || inputManifest == null || inputManifest.isBlank()) {
            return Optional.empty();
        }
        return jdbc.query(
                FIND_LATEST_SUCCEEDED,
                rs -> rs.next() ? Optional.ofNullable(rs.getString(1)) : Optional.empty(),
                seriesId,
                Date.valueOf(tradeDate),
                analysisKind,
                inputManifest
        );
    }
}
