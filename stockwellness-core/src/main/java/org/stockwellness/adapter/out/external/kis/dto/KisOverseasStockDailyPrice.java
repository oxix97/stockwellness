package org.stockwellness.adapter.out.external.kis.dto;

import java.math.BigDecimal;
import java.time.LocalDate;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 해외주식 기간별 시세 상세 (output2). TR_ID: HHDFS76240000
 *
 * <p>거래대금(tamt)은 거래량과 집계 범위가 달라 매핑하지 않는다.
 */
public record KisOverseasStockDailyPrice(
        @JsonProperty("xymd") @JsonFormat(pattern = "yyyyMMdd") LocalDate baseDate,
        @JsonProperty("open") BigDecimal openPrice,
        @JsonProperty("high") BigDecimal highPrice,
        @JsonProperty("low") BigDecimal lowPrice,
        @JsonProperty("clos") BigDecimal closePrice,
        @JsonProperty("tvol") Long volume
) {}
