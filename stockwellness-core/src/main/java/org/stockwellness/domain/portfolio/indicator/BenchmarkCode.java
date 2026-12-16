package org.stockwellness.domain.portfolio.indicator;

import java.util.Arrays;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.stockwellness.domain.stock.BenchmarkType;

/** 백테스트 API가 공개하는 벤치마크 코드와 내부 EOD 티커의 매핑입니다. */
@Getter
@RequiredArgsConstructor
public enum BenchmarkCode {
    KOSPI("KOSPI", "0001", "코스피"),
    KOSDAQ("KOSDAQ", "1001", "코스닥"),
    SP500("SP500", "SPX", "S&P 500");

    private final String code;
    private final String ticker;
    private final String displayName;

    public static BenchmarkCode fromCode(String value) {
        if (value == null || value.isBlank()) {
            return KOSPI;
        }
        return Arrays.stream(values())
                .filter(code -> code.code.equalsIgnoreCase(value)
                        || code.ticker.equalsIgnoreCase(value)
                        || (code == SP500 && ("S&P500".equalsIgnoreCase(value) || "S&P 500".equalsIgnoreCase(value))))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("지원하지 않는 벤치마크 코드입니다."));
    }

    /**
     * 백테스트 코멘트에 노출할 벤치마크 라벨을 반환합니다. 내부 EOD 티커(0001, SPX 등)는 노출하지 않습니다.
     * 알 수 없는 값은 예외 없이 공백 제거한 원문을 그대로 반환합니다.
     */
    public static String resolveCommentLabel(String rawBenchmark) {
        if (rawBenchmark == null || rawBenchmark.isBlank()) {
            return "";
        }
        String raw = rawBenchmark.trim();
        try {
            BenchmarkCode benchmark = fromCode(raw);
            return benchmark == SP500 ? benchmark.displayName : benchmark.code;
        } catch (IllegalArgumentException e) {
            return findBenchmarkTypeName(raw, raw);
        }
    }

    private static String findBenchmarkTypeName(String raw, String fallback) {
        try {
            return BenchmarkType.fromTicker(raw).getName();
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }
}
