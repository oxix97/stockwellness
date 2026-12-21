package org.stockwellness.application.service.portfolio.internal;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("PortfolioCorrelationCalculator 단위 테스트")
class PortfolioCorrelationCalculatorTest {

    private static final LocalDate D1 = LocalDate.of(2026, 1, 5);
    private static final LocalDate D2 = D1.plusDays(1);
    private static final LocalDate D3 = D1.plusDays(2);
    private static final LocalDate D4 = D1.plusDays(3);
    private static final LocalDate D5 = D1.plusDays(4);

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
    @DisplayName("상관계수 행렬 생성: 날짜별 종가를 일간 수익률로 바꿔 종목 간 상관계수를 2차원 맵으로 반환한다")
    void calculate_correlation_matrix() {
        // given: 수익률이 정확히 AAPL [1, 2, 3]%, TSLA [1.1, 1.9, 3.2]%가 되는 종가
        Map<String, Map<LocalDate, BigDecimal>> closesBySymbol = Map.of(
                "AAPL", closes(D1, "100", "101", "103.02", "106.1106"),
                "TSLA", closes(D1, "100", "101.1", "103.0209", "106.3175688")
        );

        // when
        Map<String, Map<String, BigDecimal>> matrix = calculator.calculateMatrix(closesBySymbol);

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
    @DisplayName("경계: 빈 기간·null·값 3개 미만이면 계산 불가(null)를 반환한다")
    void correlation_insufficientInputsReturnNull() {
        assertThat(calculator.calculateCorrelation(List.of(), List.of())).isNull();
        assertThat(calculator.calculateCorrelation(null, decimals("1"))).isNull();
        assertThat(calculator.calculateCorrelation(decimals("1"), decimals("2"))).isNull();
        // 값 2개면 상관계수가 항상 ±1이라 의미가 없다.
        assertThat(calculator.calculateCorrelation(decimals("1", "2"), decimals("2", "1"))).isNull();
    }

    @Test
    @DisplayName("경계: 한쪽 분산이 0이면 계산 불가(null)를 반환한다")
    void correlation_zeroVarianceReturnsNull() {
        assertThat(calculator.calculateCorrelation(decimals("1", "2", "3"), decimals("5", "5", "5"))).isNull();
    }

    @Test
    @DisplayName("경계: 길이 불일치면 계산 불가(null)를 반환한다")
    void correlation_lengthMismatchReturnsNull() {
        // 날짜가 없는 리스트는 맞출 수 없으므로 계산 불가. 날짜 정렬은 calculateCorrelationFromClosePrices가 맡는다.
        BigDecimal correlation = calculator.calculateCorrelation(decimals("1", "2", "3", "4"), decimals("1", "2", "3"));

        assertThat(correlation).isNull();
    }

    @Test
    @DisplayName("종가 입력: 한 종목에 하루가 빠져도 공통 날짜로 맞춰 상관계수를 계산한다")
    void correlationFromClosePrices_alignsByCommonDates() {
        // 공통 날짜 d1, d2, d4, d5에서 A = 100, 102, 104, 103 이고 B = 50, 51, 52, 51.5 = A / 2 이므로
        // 수익률이 같아 상관계수는 1.0000이다. (List 입력이었다면 길이 5 vs 4로 0이었다.)
        Map<LocalDate, BigDecimal> a = closes(D1, "100", "102", "101", "104", "103");
        Map<LocalDate, BigDecimal> b = closes(D1, "50", "51", "50.5", "52", "51.5");
        b.remove(D3);

        assertThat(calculator.calculateCorrelationFromClosePrices(a, b)).isEqualTo(new BigDecimal("1.0000"));
    }

    @Test
    @DisplayName("종가 입력: 공통 날짜가 2일뿐이면 수익률 1개라 계산 불가(null)다")
    void correlationFromClosePrices_insufficientOverlapReturnsNull() {
        Map<LocalDate, BigDecimal> a = closes(D1, "100", "101", "102", "103");
        Map<LocalDate, BigDecimal> b = new HashMap<>();
        b.put(D3, new BigDecimal("10"));
        b.put(D4, new BigDecimal("11"));
        b.put(D5, new BigDecimal("12"));

        assertThat(calculator.calculateCorrelationFromClosePrices(a, b)).isNull();
    }

    @Test
    @DisplayName("종가 입력: 0 이하 종가는 없는 날짜로 보고 공통 날짜에서 제외한다")
    void correlationFromClosePrices_treatsNonPositivePriceAsMissing() {
        // A의 d3=0이 빠지면 공통 날짜가 d1, d2, d4, d5가 되어 위 테스트와 같다.
        Map<LocalDate, BigDecimal> a = closes(D1, "100", "102", "0", "104", "103");
        Map<LocalDate, BigDecimal> b = closes(D1, "50", "51", "50.5", "52", "51.5");

        assertThat(calculator.calculateCorrelationFromClosePrices(a, b)).isEqualTo(new BigDecimal("1.0000"));
    }

    @Test
    @DisplayName("종가 입력: 입력 맵의 순서(최신일 우선)와 무관하다")
    void correlationFromClosePrices_independentOfMapIterationOrder() {
        Map<LocalDate, BigDecimal> ascending = closes(D1, "100", "102", "101", "104", "103");
        Map<LocalDate, BigDecimal> descending = new LinkedHashMap<>();
        for (LocalDate d : List.of(D5, D4, D3, D2, D1)) {
            descending.put(d, ascending.get(d));
        }
        Map<LocalDate, BigDecimal> other = closes(D1, "50", "49", "52", "51", "53");

        assertThat(calculator.calculateCorrelationFromClosePrices(descending, other))
                .isEqualTo(calculator.calculateCorrelationFromClosePrices(ascending, other));
    }

    @Test
    @DisplayName("행렬: 가격 수준이 아니라 일간 수익률로 계산한다 (둘 다 오르지만 수익률은 역상관)")
    void matrix_usesDailyReturnsNotPriceLevels() {
        // A 수익률 [10, 5, 10], B 수익률 [5, 10, 5]: 편차가 정확히 반대 부호라 상관계수는 -1.0000이다.
        // 가격 수준은 둘 다 오르므로 가격 상관은 강한 양수였을 것이다(추세만 반영된 허구 상관).
        Map<String, Map<LocalDate, BigDecimal>> closesBySymbol = Map.of(
                "A", closes(D1, "100", "110", "115.5", "127.05"),
                "B", closes(D1, "100", "105", "115.5", "121.275"));

        Map<String, Map<String, BigDecimal>> matrix = calculator.calculateMatrix(closesBySymbol);

        assertThat(matrix.get("A").get("B")).isEqualTo(new BigDecimal("-1.0000"));
    }

    @Test
    @DisplayName("경계: 행렬은 대각 1.0000, 대칭이며 공통 거래일이 부족한 쌍은 null이다")
    void matrix_symmetricAndInsufficientPairIsNull() {
        // A 수익률 [2, -1, 3, 0], B 수익률 [1, -1, 2, 0], C는 A·B와 겹치지 않는 날짜(d6, d7)
        Map<LocalDate, BigDecimal> c = new HashMap<>();
        c.put(D1.plusDays(5), new BigDecimal("10"));
        c.put(D1.plusDays(6), new BigDecimal("11"));
        Map<String, Map<LocalDate, BigDecimal>> closesBySymbol = Map.of(
                "A", closes(D1, "100", "102", "100.98", "104.0094", "104.0094"),
                "B", closes(D1, "100", "101", "99.99", "101.9898", "101.9898"),
                "C", c);

        Map<String, Map<String, BigDecimal>> matrix = calculator.calculateMatrix(closesBySymbol);

        assertThat(matrix.get("C").get("C")).isEqualTo(new BigDecimal("1.0000"));
        assertThat(matrix.get("A").get("B")).isEqualTo(new BigDecimal("0.9899"));
        assertThat(matrix.get("B").get("A")).isEqualTo(matrix.get("A").get("B"));
        assertThat(matrix.get("A")).containsKey("C");
        assertThat(matrix.get("A").get("C")).isNull();
        assertThat(matrix.get("C").get("B")).isNull();
    }

    @Test
    @DisplayName("경계: 행렬에서 가격 고정(거래정지) 종목과의 상관계수는 null, 대각은 1.0000이다")
    void matrix_zeroVarianceSymbolReturnsNullCell() {
        Map<String, Map<LocalDate, BigDecimal>> closesBySymbol = Map.of(
                "A", closes(D1, "100", "102", "101", "104", "103"),
                "B", closes(D1, "50", "50", "50", "50", "50"));

        Map<String, Map<String, BigDecimal>> matrix = calculator.calculateMatrix(closesBySymbol);

        assertThat(matrix.get("A")).containsKey("B");
        assertThat(matrix.get("A").get("B")).isNull();
        assertThat(matrix.get("B").get("A")).isNull();
        assertThat(matrix.get("B").get("B")).isEqualTo(new BigDecimal("1.0000"));
    }

    @Test
    @DisplayName("경계: 빈 입력이면 빈 행렬")
    void matrix_empty() {
        assertThat(calculator.calculateMatrix(Map.of())).isEmpty();
    }

    /** start부터 하루씩 늘어나는 날짜에 종가를 배치한다. HashMap이라 일부 날짜를 뺄 수 있다. */
    private static Map<LocalDate, BigDecimal> closes(LocalDate start, String... prices) {
        Map<LocalDate, BigDecimal> map = new HashMap<>();
        for (int i = 0; i < prices.length; i++) {
            map.put(start.plusDays(i), new BigDecimal(prices[i]));
        }
        return map;
    }

    private static List<BigDecimal> decimals(String... values) {
        return Arrays.stream(values).map(BigDecimal::new).toList();
    }
}
