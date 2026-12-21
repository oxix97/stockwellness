package org.stockwellness.application.service.portfolio.internal;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("PortfolioCorrelationCalculator 단위 테스트")
class PortfolioCorrelationCalculatorTest {

    private final PortfolioCorrelationCalculator calculator = new PortfolioCorrelationCalculator();

    @Test
    @DisplayName("상관계수 계산: 두 종목의 수익률 리스트를 기반으로 상관계수를 산출한다")
    void calculate_correlation() {
        // given
        List<BigDecimal> returnsA = List.of(BigDecimal.valueOf(1), BigDecimal.valueOf(2), BigDecimal.valueOf(3));
        List<BigDecimal> returnsB = List.of(BigDecimal.valueOf(1.1), BigDecimal.valueOf(1.9), BigDecimal.valueOf(3.2));

        // when
        BigDecimal correlation = calculator.calculateCorrelation(returnsA, returnsB);

        // then
        // Same as beta test logic, but normalized by both variances.
        // Cov(A,B) = 0.7
        // Var(A) = 0.6666...
        // Var(B) = 0.7488...
        // Corr = 0.7 / sqrt(0.6666 * 0.7488) = 0.7 / 0.7066 = 0.9907
        assertThat(correlation).isEqualByComparingTo(BigDecimal.valueOf(0.9907));
    }

    @Test
    @DisplayName("상관계수 행렬 생성: 여러 종목 간의 상관계수를 2차원 맵 형태로 반환한다")
    void calculate_correlation_matrix() {
        // given
        Map<String, List<BigDecimal>> returnsMap = Map.of(
                "AAPL", List.of(BigDecimal.valueOf(1), BigDecimal.valueOf(2), BigDecimal.valueOf(3)),
                "TSLA", List.of(BigDecimal.valueOf(1.1), BigDecimal.valueOf(1.9), BigDecimal.valueOf(3.2))
        );

        // when
        Map<String, Map<String, BigDecimal>> matrix = calculator.calculateMatrix(returnsMap);

        // then
        assertThat(matrix.get("AAPL").get("AAPL")).isEqualByComparingTo(BigDecimal.ONE);
        assertThat(matrix.get("AAPL").get("TSLA")).isEqualByComparingTo(BigDecimal.valueOf(0.9907));
    }

    // ---- #369 기댓값·경계값 ----
    // 공식: Corr = Σ(a편차 × b편차) / sqrt(Σa편차^2 × Σb편차^2). n으로 나누는 단계는 분자·분모에서 상쇄된다.
    // 결과 스케일 4, HALF_UP. 중간 계산은 DECIMAL64(16자리). 비교는 스케일 4 값 그대로 한다(허용 오차 0).

    @Test
    @DisplayName("정상: 손 계산 기댓값 7 / sqrt(50) = 0.98994949... -> 0.9899")
    void correlation_handComputed() {
        // A = [2, -1, 3, 0], mean 1,   편차 [1, -2, 2, -1],         Σ편차^2 = 10
        // B = [1, -1, 2, 0], mean 0.5, 편차 [0.5, -1.5, 1.5, -0.5], Σ편차^2 = 5
        // Σ편차곱 = 0.5 + 3 + 3 + 0.5 = 7 -> Corr = 7 / sqrt(10 × 5) = 0.98994949...
        BigDecimal correlation = calculator.calculateCorrelation(decimals("2", "-1", "3", "0"), decimals("1", "-1", "2", "0"));

        assertThat(correlation).isEqualTo(new BigDecimal("0.9899"));
    }

    @Test
    @DisplayName("정상: 완전 역상관은 -1.0000, 전 구간 음수 수익률의 정비례는 1.0000")
    void correlation_perfectNegativeAndAllNegative() {
        assertThat(calculator.calculateCorrelation(decimals("1", "2", "3"), decimals("3", "2", "1")))
                .isEqualTo(new BigDecimal("-1.0000"));
        assertThat(calculator.calculateCorrelation(decimals("-1", "-2", "-3"), decimals("-2", "-4", "-6")))
                .isEqualTo(new BigDecimal("1.0000"));
    }

    @Test
    @DisplayName("경계: 빈 기간·null·값 1개·분산 0이면 0을 반환한다 (null·예외 아님)")
    void correlation_degenerateInputsReturnZero() {
        assertThat(calculator.calculateCorrelation(List.of(), List.of())).isEqualByComparingTo("0");
        assertThat(calculator.calculateCorrelation(null, decimals("1"))).isEqualByComparingTo("0");
        // 값 1개: 편차가 0이라 분모 0
        assertThat(calculator.calculateCorrelation(decimals("1"), decimals("2"))).isEqualByComparingTo("0");
        // 한쪽 분산 0(분모 0)
        assertThat(calculator.calculateCorrelation(decimals("1", "2", "3"), decimals("5", "5", "5"))).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("경계: 길이 불일치(휴장일 누락)면 0을 반환한다")
    void correlation_lengthMismatchReturnsZero() {
        // 결함: 한 종목만 하루 가격이 빠지면 날짜를 맞추지 않고 0(무상관)을 반환한다.
        // PortfolioHealthCalculator는 평균 상관계수 0.2 미만에 분산 점수 +10을 주므로,
        // 데이터 누락이 "분산 효과 좋음"으로 해석된다.
        BigDecimal correlation = calculator.calculateCorrelation(decimals("1", "2", "3", "4"), decimals("1", "2", "3"));

        assertThat(correlation).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("경계: 행렬은 대각 1.0000, 대칭이며 길이가 다른 쌍은 0이다")
    void matrix_symmetricAndMismatchedPairIsZero() {
        Map<String, List<BigDecimal>> returnsMap = Map.of(
                "A", decimals("2", "-1", "3", "0"),
                "B", decimals("1", "-1", "2", "0"),
                "C", decimals("1", "2", "3"));

        Map<String, Map<String, BigDecimal>> matrix = calculator.calculateMatrix(returnsMap);

        assertThat(matrix.get("C").get("C")).isEqualTo(new BigDecimal("1.0000"));
        assertThat(matrix.get("A").get("B")).isEqualTo(new BigDecimal("0.9899"));
        assertThat(matrix.get("B").get("A")).isEqualTo(matrix.get("A").get("B"));
        assertThat(matrix.get("A").get("C")).isEqualByComparingTo("0");
        assertThat(matrix.get("C").get("B")).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("경계: 빈 입력이면 빈 행렬")
    void matrix_empty() {
        assertThat(calculator.calculateMatrix(Map.of())).isEmpty();
    }

    private static List<BigDecimal> decimals(String... values) {
        return Arrays.stream(values).map(BigDecimal::new).toList();
    }
}
