package org.stockwellness.adapter.out.external.kis.adapter;

import java.time.LocalDate;
import java.util.List;

import io.github.resilience4j.ratelimiter.RateLimiter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.stockwellness.adapter.out.external.kis.dto.BenchmarkPriceData;
import org.stockwellness.adapter.out.external.kis.dto.KisInvestorTradeByStockDaily;
import org.stockwellness.adapter.out.external.kis.exception.KisApiException;
import org.stockwellness.domain.stock.Stock;
import org.stockwellness.domain.stock.Currency;
import org.stockwellness.domain.stock.MarketType;
import org.stockwellness.domain.stock.StockStatus;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class KisDailyPriceAdapterTest {

    private KisDailyPriceAdapter adapter;
    private MockRestServiceServer mockServer;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        mockServer = MockRestServiceServer.bindTo(builder).build();
        RestClient restClient = builder.baseUrl("https://openapi.koreainvestment.com:9443").build();
        adapter = new KisDailyPriceAdapter(restClient, RateLimiter.ofDefaults("kisRateLimiter"));
    }

    @Test
    @DisplayName("국내 지수 일별 시세 조회는 날짜 파라미터를 전달하고 정상 응답을 매핑한다")
    void fetchIndexDailyPrices_success() {
        String indexCode = "0001";
        LocalDate startDate = LocalDate.of(2026, 4, 2);
        LocalDate endDate = LocalDate.of(2026, 4, 9);

        String mockResponse = """
                {
                  "rtCd": "0",
                  "msgCd": "MCA00000",
                  "msg1": "정상처리 되었습니다.",
                  "output2": [
                    {
                      "stck_bsop_date": "20260409",
                      "bstp_nmix_prpr": "2510.00",
                      "bstp_nmix_oprc": "2500.00",
                      "bstp_nmix_hgpr": "2520.00",
                      "bstp_nmix_lwpr": "2490.00",
                      "acml_vol": "120000",
                      "acml_tr_pbmn": "12000",
                      "bstp_nmix_prdy_vrss": "10.00",
                      "bstp_nmix_prdy_ctrt": "0.40"
                    },
                    {
                      "stck_bsop_date": "20260401",
                      "bstp_nmix_prpr": "2480.00",
                      "bstp_nmix_oprc": "2470.00",
                      "bstp_nmix_hgpr": "2490.00",
                      "bstp_nmix_lwpr": "2460.00",
                      "acml_vol": "100000",
                      "acml_tr_pbmn": "10000",
                      "bstp_nmix_prdy_vrss": "-5.00",
                      "bstp_nmix_prdy_ctrt": "-0.20"
                    }
                  ]
                }
                """;

        mockServer.expect(requestTo(containsString("/uapi/domestic-stock/v1/quotations/inquire-daily-indexchartprice")))
                .andExpect(requestTo(containsString("FID_INPUT_DATE_1=20260402")))
                .andExpect(requestTo(containsString("FID_INPUT_DATE_2=20260409")))
                .andExpect(requestTo(containsString("FID_INPUT_ISCD=0001")))
                .andExpect(header("tr_id", "FHKUP03500100"))
                .andRespond(withSuccess(mockResponse, MediaType.APPLICATION_JSON));

        List<BenchmarkPriceData> result = adapter.fetchIndexDailyPrices(indexCode, startDate, endDate);

        assertThat(result).hasSize(1);
        assertThat(result.getFirst().baseDate()).isEqualTo(LocalDate.of(2026, 4, 9));
        assertThat(result.getFirst().closePrice()).isEqualByComparingTo("2510.00");
        mockServer.verify();
    }

    @Test
    @DisplayName("국내 지수 일별 시세 조회는 KIS 업무 오류를 예외로 전파한다")
    void fetchIndexDailyPrices_throwsWhenBusinessErrorOccurs() {
        String mockResponse = """
                {
                  "rtCd": "1",
                  "msgCd": "INPUT_ERROR",
                  "msg1": "입력값 오류"
                }
                """;

        mockServer.expect(requestTo(containsString("/uapi/domestic-stock/v1/quotations/inquire-daily-indexchartprice")))
                .andRespond(withSuccess(mockResponse, MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> adapter.fetchIndexDailyPrices("0001", LocalDate.of(2026, 4, 2), LocalDate.of(2026, 4, 9)))
                .isInstanceOf(KisApiException.class)
                .hasMessageContaining("입력값 오류");
    }

    @Test
    @DisplayName("신규 지수 적재 경로는 FHKUP03500100 output2 원문 날짜와 가격을 유지한다")
    void fetchRawIndexDailyPrices_usesKisDailyIndexChartContract() {
        mockServer.expect(requestTo(containsString("/uapi/domestic-stock/v1/quotations/inquire-daily-indexchartprice")))
                .andExpect(requestTo(containsString("FID_COND_MRKT_DIV_CODE=U")))
                .andExpect(requestTo(containsString("FID_INPUT_DATE_1=20260402")))
                .andExpect(requestTo(containsString("FID_INPUT_DATE_2=20260409")))
                .andExpect(requestTo(containsString("FID_INPUT_ISCD=0001")))
                .andExpect(header("tr_id", "FHKUP03500100"))
                .andRespond(withSuccess("""
                        {"rtCd":"0","output2":[{"stck_bsop_date":"20260409","bstp_nmix_prpr":"2510.00","acml_vol":"120000"}]}
                        """, MediaType.APPLICATION_JSON));

        var result = adapter.fetchRawIndexDailyPrices("0001", LocalDate.of(2026, 4, 2), LocalDate.of(2026, 4, 9));

        assertThat(result).singleElement().satisfies(row -> {
            assertThat(row.stckBsopDate()).isEqualTo("20260409");
            assertThat(row.sectorIndexPrice()).isEqualTo("2510.00");
        });
        mockServer.verify();
    }

    @Test
    @DisplayName("해외 지수 일별 시세 조회 성공 테스트")
    void fetchOverseasIndexDailyPrices_success() {
        // given
        String indexCode = "SPX";
        LocalDate startDate = LocalDate.of(2026, 3, 30);
        
        String mockResponse = """
                {
                  "output1": {
                    "ovrs_nmix_prpr": "5200.00"
                  },
                  "output2": [
                    {
                      "stck_bsop_date": "20260401",
                      "ovrs_nmix_prpr": "5250.00",
                      "ovrs_nmix_oprc": "5200.00",
                      "ovrs_nmix_hgpr": "5260.00",
                      "ovrs_nmix_lwpr": "5190.00",
                      "acml_vol": "1000",
                      "mod_yn": "0"
                    },
                    {
                      "stck_bsop_date": "20260331",
                      "ovrs_nmix_prpr": "5200.00",
                      "ovrs_nmix_oprc": "5180.00",
                      "ovrs_nmix_hgpr": "5210.00",
                      "ovrs_nmix_lwpr": "5170.00",
                      "acml_vol": "900",
                      "mod_yn": "0"
                    },
                    {
                      "stck_bsop_date": "20260329",
                      "ovrs_nmix_prpr": "5150.00",
                      "ovrs_nmix_oprc": "5140.00",
                      "ovrs_nmix_hgpr": "5160.00",
                      "ovrs_nmix_lwpr": "5130.00",
                      "acml_vol": "800",
                      "mod_yn": "0"
                    }
                  ]
                }
                """;

        mockServer.expect(requestTo(containsString("/uapi/overseas-price/v1/quotations/inquire-daily-chartprice")))
                .andExpect(requestTo(containsString("FID_INPUT_DATE_1=20260316")))
                .andExpect(requestTo(containsString("FID_INPUT_DATE_2=20260401")))
                .andExpect(requestTo(containsString("FID_INPUT_ISCD=SPX")))
                .andExpect(header("tr_id", "FHKST03030100"))
                .andRespond(withSuccess(mockResponse, MediaType.APPLICATION_JSON));

        // when
        LocalDate endDate = LocalDate.of(2026, 4, 1);
        List<BenchmarkPriceData> result = adapter.fetchOverseasIndexDailyPrices(indexCode, startDate, endDate);

        // then
        assertThat(result).hasSize(2); // 3/30 이후인 4/1, 3/31 데이터만 포함되어야 함
        assertThat(result.get(0).baseDate()).isEqualTo(LocalDate.of(2026, 4, 1));
        assertThat(result.get(1).baseDate()).isEqualTo(LocalDate.of(2026, 3, 31));
        mockServer.verify();
    }

    @Test
    @DisplayName("한국 공휴일 단건 해외 지수 시세 조회 시 FID_INPUT_DATE_1을 14일 앞으로 보정하고 요청 범위 내 결과만 반환한다")
    void fetchOverseasIndexDailyPrices_padsStartDateBy14DaysForSingleDayKrHolidaySync() {
        String indexCode = "SPX";
        LocalDate holidayDate = LocalDate.of(2026, 3, 2);

        String mockResponse = """
                {
                  "rtCd": "0",
                  "output1": {
                    "ovrs_nmix_prpr": "5900.00"
                  },
                  "output2": [
                    {
                      "stck_bsop_date": "20260302",
                      "ovrs_nmix_prpr": "5900.00",
                      "ovrs_nmix_oprc": "5880.00",
                      "ovrs_nmix_hgpr": "5910.00",
                      "ovrs_nmix_lwpr": "5870.00",
                      "acml_vol": "1000",
                      "mod_yn": "0"
                    },
                    {
                      "stck_bsop_date": "20260227",
                      "ovrs_nmix_prpr": "5850.00",
                      "ovrs_nmix_oprc": "5840.00",
                      "ovrs_nmix_hgpr": "5860.00",
                      "ovrs_nmix_lwpr": "5830.00",
                      "acml_vol": "900",
                      "mod_yn": "0"
                    }
                  ]
                }
                """;

        mockServer.expect(requestTo(containsString("/uapi/overseas-price/v1/quotations/inquire-daily-chartprice")))
                .andExpect(requestTo(containsString("FID_INPUT_DATE_1=20260216")))
                .andExpect(requestTo(containsString("FID_INPUT_DATE_2=20260302")))
                .andExpect(requestTo(containsString("FID_INPUT_ISCD=SPX")))
                .andExpect(header("tr_id", "FHKST03030100"))
                .andRespond(withSuccess(mockResponse, MediaType.APPLICATION_JSON));

        List<BenchmarkPriceData> result = adapter.fetchOverseasIndexDailyPrices(indexCode, holidayDate, holidayDate);

        assertThat(result).hasSize(1);
        assertThat(result.getFirst().baseDate()).isEqualTo(LocalDate.of(2026, 3, 2));
        mockServer.verify();
    }

    @Test
    @DisplayName("종목별 일별 수급 조회는 공식 FHPTJ04160001 요청 계약과 원천 유형 필드를 매핑한다")
    void fetchInvestorTradeByStockDaily_usesTheDocumentedRequestAndMapsInvestorTypes() {
        Stock stock = Stock.of("005930", "KR7005930003", "삼성전자", MarketType.KOSPI,
                Currency.KRW, null, StockStatus.ACTIVE);
        LocalDate tradeDate = LocalDate.of(2026, 10, 5);
        mockServer.expect(requestTo(containsString("/uapi/domestic-stock/v1/quotations/investor-trade-by-stock-daily")))
                .andExpect(requestTo(containsString("FID_COND_MRKT_DIV_CODE=J")))
                .andExpect(requestTo(containsString("FID_INPUT_ISCD=005930")))
                .andExpect(requestTo(containsString("FID_INPUT_DATE_1=20261005")))
                .andExpect(requestTo(containsString("FID_ORG_ADJ_PRC=")))
                .andExpect(requestTo(containsString("FID_ETC_CLS_CODE=")))
                .andExpect(header("tr_id", "FHPTJ04160001"))
                .andRespond(withSuccess("""
                        {"rtCd":"0","output1":{},"output2":[{
                          "stck_bsop_date":"20261005",
                          "frgn_ntby_qty":"-1","frgn_ntby_tr_pbmn":"-2",
                          "orgn_ntby_qty":"3","orgn_ntby_tr_pbmn":"4",
                          "prsn_ntby_qty":"5","prsn_ntby_tr_pbmn":"6",
                          "scrt_ntby_qty":"7","scrt_ntby_tr_pbmn":"8",
                          "insu_ntby_qty":"9","insu_ntby_tr_pbmn":"10",
                          "ivtr_ntby_qty":"11","ivtr_ntby_tr_pbmn":"12",
                          "pe_fund_ntby_vol":"13","pe_fund_ntby_tr_pbmn":"14",
                          "bank_ntby_qty":"15","bank_ntby_tr_pbmn":"16",
                          "fund_ntby_qty":"17","fund_ntby_tr_pbmn":"18",
                          "mrbn_ntby_qty":"19","mrbn_ntby_tr_pbmn":"20",
                          "etc_orgt_ntby_vol":"21","etc_orgt_ntby_tr_pbmn":"22",
                          "etc_corp_ntby_vol":"23","etc_corp_ntby_tr_pbmn":"24",
                          "etc_ntby_qty":"25","etc_ntby_tr_pbmn":"26"
                        }]}
                        """, MediaType.APPLICATION_JSON));

        List<KisInvestorTradeByStockDaily> result = adapter.fetchInvestorTradeByStockDaily(stock, tradeDate);

        assertThat(result).singleElement().satisfies(row -> {
            assertThat(row.baseDate()).isEqualTo("20261005");
            assertThat(row.foreignNetQuantity()).isEqualTo("-1");
            assertThat(row.financialInvestmentNetAmount()).isEqualTo("8");
            assertThat(row.privateFundNetQuantity()).isEqualTo("13");
            assertThat(row.otherCorporateNetAmount()).isEqualTo("24");
        });
        mockServer.verify();
    }

    @Test
    @DisplayName("해외 지수 일별 시세 조회는 KIS 업무 오류를 예외로 전파한다")
    void fetchOverseasIndexDailyPrices_throwsWhenBusinessErrorOccurs() {
        String mockResponse = """
                {
                  "rtCd": "1",
                  "msgCd": "NO_DATA",
                  "msg1": "조회 결과가 없습니다."
                }
                """;

        mockServer.expect(requestTo(containsString("/uapi/overseas-price/v1/quotations/inquire-daily-chartprice")))
                .andRespond(withSuccess(mockResponse, MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> adapter.fetchOverseasIndexDailyPrices("SPX", LocalDate.of(2026, 4, 2), LocalDate.of(2026, 4, 9)))
                .isInstanceOf(KisApiException.class)
                .hasMessageContaining("조회 결과가 없습니다.");
    }
}
