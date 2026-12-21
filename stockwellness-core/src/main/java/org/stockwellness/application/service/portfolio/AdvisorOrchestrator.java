package org.stockwellness.application.service.portfolio;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.stockwellness.application.port.out.portfolio.AiAdviceProviderPort;
import org.stockwellness.application.port.out.portfolio.PortfolioPort;
import org.stockwellness.application.port.out.portfolio.SaveAdvisorPort;
import org.stockwellness.application.service.portfolio.internal.AdvisorAiDataLoader;
import org.stockwellness.domain.portfolio.Portfolio;
import org.stockwellness.domain.portfolio.advisor.AdvisorReport;
import org.stockwellness.domain.portfolio.exception.PortfolioNotFoundException;

@Slf4j
@Service
@RequiredArgsConstructor
public class AdvisorOrchestrator {

    private final PortfolioPort portfolioPort;
    private final AdvisorAiDataLoader dataLoader;
    private final AiAdviceProviderPort aiAdviceProviderPort;
    private final SaveAdvisorPort saveAdvisorPort;
    private final ObjectMapper objectMapper;

    @Value("${spring.ai.openai.chat.options.model:gpt-4o-mini}")
    private String modelVersion = "gpt-4o-mini";

    @Value("${app.ai.enabled:false}")
    private boolean aiEnabled;

    private static final int BATCH_SIZE = 100;

    /**
     * 특정 포트폴리오에 대해 AI 조언을 생성하고 저장한다.
     */
    @Transactional
    public void generateAndSaveAdvice(Long portfolioId) {
        if (!aiEnabled) {
            log.info("AI 어드바이저 기능이 비활성화되어 조언 생성을 건너뜁니다. portfolioId={}", portfolioId);
            return;
        }

        Portfolio portfolio = portfolioPort.findById(portfolioId)
                .orElseThrow(PortfolioNotFoundException::new);

        log.info("🚀 Generating AI advice for portfolio: {} ({})", portfolio.getName(), portfolioId);

        try {
            var context = dataLoader.loadContext(portfolioId);
            var aiResult = aiAdviceProviderPort.getRebalancingAdvice(context);

            AdvisorReport report = AdvisorReport.create(
                    portfolioId,
                    modelVersion,
                    "unversioned",
                    contextHash(context),
                    aiResult.adviceContent(),
                    aiResult.primaryAction()
            );

            saveAdvisorPort.saveReport(report);
            log.info("✅ Successfully saved AI advice for portfolio: {}", portfolioId);
        } catch (Exception e) {
            log.error("❌ Failed to generate AI advice for portfolio {}: {}", portfolioId, e.getMessage());
            throw e; // Rethrow to let the caller (scheduler) know it failed
        }
    }

    private String contextHash(Object context) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(objectMapper.writeValueAsBytes(context)));
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Unable to fingerprint advisor input", e);
        }
    }

    /**
     * 모든 사용자의 포트폴리오에 대해 AI 조언을 생성한다. (스케줄러용)
     */
    public void runAllPortfolios() {
        if (!aiEnabled) {
            log.info("AI 어드바이저 기능이 비활성화되어 주간 오케스트레이션을 건너뜁니다.");
            return;
        }

        log.info("📢 Starting AI Advisor Orchestration in batches (size: {})", BATCH_SIZE);

        int offset = 0;
        int totalProcessed = 0;

        while (true) {
            List<Long> portfolioIds = portfolioPort.findAllIds(offset, BATCH_SIZE);
            if (portfolioIds.isEmpty()) {
                break;
            }

            log.info("Processing batch: offset={}, size={}", offset, portfolioIds.size());

            for (Long id : portfolioIds) {
                try {
                    generateAndSaveAdvice(id);
                    totalProcessed++;
                } catch (Exception e) {
                    log.error("⚠️ Error processing portfolio {}: {}", id, e.getMessage());
                }
            }

            offset += BATCH_SIZE;
        }

        log.info("✅ Completed AI Advisor Orchestration. Total processed: {}", totalProcessed);
    }
}
