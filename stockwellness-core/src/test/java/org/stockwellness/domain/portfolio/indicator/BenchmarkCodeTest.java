package org.stockwellness.domain.portfolio.indicator;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("BenchmarkCode 코멘트 라벨 단위 테스트")
class BenchmarkCodeTest {

    @Test
    @DisplayName("내부 EOD 티커와 공개 코드를 코멘트용 라벨로 변환한다")
    void resolveCommentLabel() {
        assertThat(BenchmarkCode.resolveCommentLabel("0001")).isEqualTo("KOSPI");
        assertThat(BenchmarkCode.resolveCommentLabel("kospi")).isEqualTo("KOSPI");
        assertThat(BenchmarkCode.resolveCommentLabel("1001")).isEqualTo("KOSDAQ");
        assertThat(BenchmarkCode.resolveCommentLabel("KOSDAQ")).isEqualTo("KOSDAQ");
        assertThat(BenchmarkCode.resolveCommentLabel("SPX")).isEqualTo("S&P 500");
        assertThat(BenchmarkCode.resolveCommentLabel("SP500")).isEqualTo("S&P 500");
        assertThat(BenchmarkCode.resolveCommentLabel("S&P500")).isEqualTo("S&P 500");
        assertThat(BenchmarkCode.resolveCommentLabel("S&P 500")).isEqualTo("S&P 500");
    }

    @Test
    @DisplayName("그 외 지수는 BenchmarkType 이름, 알 수 없는 값은 원문을 반환하며 예외를 던지지 않는다")
    void resolveCommentLabelFallbacks() {
        assertThat(BenchmarkCode.resolveCommentLabel("2001")).isEqualTo("코스피 200");
        assertThat(BenchmarkCode.resolveCommentLabel(" XYZ ")).isEqualTo("XYZ");
        assertThat(BenchmarkCode.resolveCommentLabel(null)).isEmpty();
        assertThat(BenchmarkCode.resolveCommentLabel("  ")).isEmpty();
    }
}
