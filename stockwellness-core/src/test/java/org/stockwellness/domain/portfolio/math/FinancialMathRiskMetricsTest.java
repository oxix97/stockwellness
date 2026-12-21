package org.stockwellness.domain.portfolio.math;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;

import org.assertj.core.data.Offset;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #369 공분산·Beta·표준편차 기댓값·경계값 테스트.
 *
 * <p>공통 규칙(현재 구현 기준)
 * <ul>
 *   <li>입력은 일간 수익률(%) 리스트다. 날짜가 아니라 인덱스로 짝을 맞춘다.</li>
 *   <li>공분산·분산·표준편차는 모분산(n으로 나눔) 기준이다. 표본(n-1)이 아니다.</li>
 *   <li>정밀도: MathContext(16, HALF_UP). 고정 소수 스케일 반올림은 하지 않는다.</li>
 *   <li>허용 오차: 1e-12 (16자리 유효숫자 반올림 오차 흡수).</li>
 * </ul>
 */
@DisplayName("FinancialMath 공분산·Beta·표준편차 기댓값/경계값 (#369)")
class FinancialMathRiskMetricsTest {

    private static final Offset<BigDecimal> TOLERANCE = Offset.offset(new BigDecimal("1e-12"));

    // 공통 입력
    // Rp(포트폴리오) = [2, -1, 3, 0] (%), mean = 1,   편차 = [ 1,  -2,  2,  -1]
    // Rm(벤치마크)   = [1, -1, 2, 0] (%), mean = 0.5, 편차 = [0.5, -1.5, 1.5, -0.5]
    // Σ편차곱 = 0.5 + 3 + 3 + 0.5 = 7       -> Cov = 7 / 4 = 1.75
    // Σ(Rm편차)^2 = 0.25 + 2.25 + 2.25 + 0.25 = 5 -> Var(Rm) = 5 / 4 = 1.25
    // Σ(Rp편차)^2 = 1 + 4 + 4 + 1 = 10      -> Var(Rp) = 2.5, Std(Rp) = sqrt(2.5)
    // Beta = Cov / Var(Rm) = 1.75 / 1.25 = 1.4
    private static final List<BigDecimal> RP = decimals("2", "-1", "3", "0");
    private static final List<BigDecimal> RM = decimals("1", "-1", "2", "0");

    @Nested
    @DisplayName("공분산")
    class Covariance {

        @Test
        @DisplayName("정상: 모공분산 = Σ(편차곱)/n = 7/4 = 1.75")
        void expectedValue() {
            assertThat(FinancialMath.calculateCovariance(RP, RM)).isEqualByComparingTo("1.75");
        }

        @Test
        @DisplayName("경계: 빈 기간·값 1개·null·길이 불일치는 0을 반환한다")
        void boundaries() {
            assertThat(FinancialMath.calculateCovariance(List.of(), List.of())).isEqualByComparingTo("0");
            assertThat(FinancialMath.calculateCovariance(decimals("1"), decimals("2"))).isEqualByComparingTo("0");
            assertThat(FinancialMath.calculateCovariance(null, RM)).isEqualByComparingTo("0");
            // 휴장일로 한쪽 수익률이 빠진 경우: 4개 vs 3개
            assertThat(FinancialMath.calculateCovariance(RP, RM.subList(0, 3))).isEqualByComparingTo("0");
        }
    }

    @Nested
    @DisplayName("Beta = Cov(Rp, Rm) / Var(Rm)")
    class Beta {

        @Test
        @DisplayName("정상: 1.75 / 1.25 = 1.4")
        void expectedValue() {
            assertThat(FinancialMath.calculateBeta(RP, RM)).isCloseTo(new BigDecimal("1.4"), TOLERANCE);
        }

        @Test
        @DisplayName("정상: 전 구간 음수 수익률이어도 부호와 무관하게 Beta를 계산한다")
        void allNegativeReturns() {
            // Rp = [-2, -4, -6], mean -4, 편차 [2, 0, -2]
            // Rm = [-1, -2, -3], mean -2, 편차 [1, 0, -1]
            // Cov = (2 + 0 + 2) / 3 = 4/3, Var(Rm) = (1 + 0 + 1) / 3 = 2/3
            // Beta = (4/3) / (2/3) = 2
            BigDecimal beta = FinancialMath.calculateBeta(decimals("-2", "-4", "-6"), decimals("-1", "-2", "-3"));

            assertThat(beta).isCloseTo(new BigDecimal("2"), TOLERANCE);
        }

        @Test
        @DisplayName("경계: 빈 기간·null이면 1을 반환한다 (null·예외 아님)")
        void emptyOrNullReturnsOne() {
            assertThat(FinancialMath.calculateBeta(List.of(), List.of())).isEqualByComparingTo("1");
            assertThat(FinancialMath.calculateBeta(null, RM)).isEqualByComparingTo("1");
            assertThat(FinancialMath.calculateBeta(RP, null)).isEqualByComparingTo("1");
        }

        @Test
        @DisplayName("경계: 수익률 1개면 Var(Rm)=0 이므로 1을 반환한다")
        void singleReturnReturnsOne() {
            assertThat(FinancialMath.calculateBeta(decimals("3"), decimals("1"))).isEqualByComparingTo("1");
        }

        @Test
        @DisplayName("경계: 벤치마크 분산 0(분모 0)이면 1을 반환한다")
        void zeroBenchmarkVarianceReturnsOne() {
            // Rm = [1, 1, 1] -> Var(Rm) = 0 -> 0으로 나누지 않고 1로 대체
            assertThat(FinancialMath.calculateBeta(decimals("1", "2", "3"), decimals("1", "1", "1")))
                    .isEqualByComparingTo("1");
        }

        @Test
        @DisplayName("경계: 벤치마크 길이 불일치(휴장일 누락)면 1을 반환한다")
        void lengthMismatchReturnsOne() {
            // 결함: 벤치마크에 하루치 수익률이 빠지면 날짜 교집합으로 맞추지 않고
            // 시장과 같은 움직임(Beta=1)으로 조용히 대체한다. 실제 Beta(1.4)와 다르고
            // 호출자는 "계산 불가"와 "Beta가 정확히 1"을 구분할 수 없다.
            assertThat(FinancialMath.calculateBeta(RP, RM.subList(0, 3))).isEqualByComparingTo("1");
        }

        @Test
        @DisplayName("경계: 길이만 같으면 날짜가 어긋나도 인덱스 순서로 짝지어 계산한다")
        void alignsByIndexNotByDate() {
            // 결함: List 입력에는 날짜가 없어 인덱스로 짝을 맞춘다.
            // 포트폴리오 [d1,d2,d3,d4], 벤치마크 [d1,d2,d4,d5]처럼 하루씩 밀려도
            // 길이가 같으면 그대로 계산된다. 여기서는 Rm을 한 칸 밀어 [0,1,-1,2]로 넣는다.
            // Rm' mean = 0.5, 편차 [-0.5, 0.5, -1.5, 1.5]
            // Σ편차곱 = (1)(-0.5) + (-2)(0.5) + (2)(-1.5) + (-1)(1.5) = -0.5 - 1 - 3 - 1.5 = -6
            // Cov = -1.5, Var = 5/4 = 1.25 -> Beta = -1.2 (정렬된 값 1.4와 부호까지 다름)
            BigDecimal beta = FinancialMath.calculateBeta(RP, decimals("0", "1", "-1", "2"));

            assertThat(beta).isCloseTo(new BigDecimal("-1.2"), TOLERANCE);
        }
    }

    @Nested
    @DisplayName("표준편차(일간 변동성)")
    class StandardDeviation {

        @Test
        @DisplayName("정상: 모표준편차 = sqrt(Σ편차^2 / n) = sqrt(10/4) = 1.5811388300841898")
        void expectedValue() {
            assertThat(FinancialMath.calculateStandardDeviation(RP))
                    .isCloseTo(new BigDecimal("1.5811388300841898"), TOLERANCE);
        }

        @Test
        @DisplayName("정상: 연환산 변동성 = 일간 표준편차 × sqrt(252)")
        void annualizedVolatility() {
            // 1 × sqrt(252) = 15.874507866387544
            assertThat(FinancialMath.annualizeVolatility(BigDecimal.ONE))
                    .isCloseTo(new BigDecimal("15.874507866387544"), TOLERANCE);
        }

        @Test
        @DisplayName("경계: 빈 기간·값 1개·null·분산 0이면 0을 반환한다")
        void boundaries() {
            assertThat(FinancialMath.calculateStandardDeviation(List.of())).isEqualByComparingTo("0");
            assertThat(FinancialMath.calculateStandardDeviation(decimals("5"))).isEqualByComparingTo("0");
            assertThat(FinancialMath.calculateStandardDeviation(null)).isEqualByComparingTo("0");
            assertThat(FinancialMath.calculateStandardDeviation(decimals("1", "1", "1"))).isEqualByComparingTo("0");
        }
    }

    private static List<BigDecimal> decimals(String... values) {
        return Arrays.stream(values).map(BigDecimal::new).toList();
    }
}
