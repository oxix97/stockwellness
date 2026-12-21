package org.stockwellness.application.port.in.portfolio.result;

import java.time.OffsetDateTime;

import org.stockwellness.domain.portfolio.advisor.AdviceAction;

/**
 * AI 어드바이저 조언 결과 DTO
 */
public record AdviceResponse(
        String content,
        AdviceAction action,
        OffsetDateTime createdAt
) {
}
