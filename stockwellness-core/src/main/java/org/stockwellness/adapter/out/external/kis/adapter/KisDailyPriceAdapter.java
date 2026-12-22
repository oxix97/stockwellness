package org.stockwellness.adapter.out.external.kis.adapter;

import java.time.LocalDate;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.function.Supplier;
import static java.time.format.DateTimeFormatter.BASIC_ISO_DATE;

import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.retry.Retry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.stockwellness.adapter.out.external.kis.config.ResilienceConfig;
import org.stockwellness.adapter.out.external.kis.dto.*;
import org.stockwellness.adapter.out.external.kis.exception.KisApiException;
import org.stockwellness.application.port.out.external.kis.KisDailyPricePort;
import org.stockwellness.application.port.out.external.kis.KisIndexPricePort;
import org.stockwellness.domain.stock.MarketType;
import org.stockwellness.domain.stock.Stock;

@Slf4j
@Component
public class KisDailyPriceAdapter implements KisDailyPricePort, KisIndexPricePort {
    private static final String RAW_PRICE_FLAG = "1";
    private static final String ADJUSTED_PRICE_FLAG = "0";
    // KIS FHKST03030100 caps output2 size to KR business days in [FID_INPUT_DATE_1, FID_INPUT_DATE_2],
    // so prepending 14 calendar days prevents leading US trading days from being truncated across Korean
    // holidays while the adapter still filters results strictly to [startDate, endDate].
    private static final long OVERSEAS_INDEX_KR_HOLIDAY_LOOKBACK_DAYS = 14L;

    private final RestClient kisApiClient;
    private final Retry kisRetry = Retry.of("kisRetry", ResilienceConfig.kisRetryConfig());
    private final RateLimiter kisRateLimiter;

    public KisDailyPriceAdapter(@Qualifier("kisApiClient") RestClient kisApiClient, RateLimiter kisRateLimiter) {
        this.kisApiClient = kisApiClient;
        this.kisRateLimiter = kisRateLimiter;
    }

    /**
     * 멀티 종목 시세 조회 (최대 30종목)
     */
    public List<KisMultiStockPriceDetail> fetchMultiStockPrices(List<String> tickers) {
        return executeWithRetry(() -> {
            KisResponse<List<KisMultiStockPriceDetail>> response = kisApiClient.get()
                    .uri(uriBuilder -> {
                        uriBuilder.path("/uapi/domestic-stock/v1/quotations/intstock-multprice");
                        for (int i = 0; i < Math.min(tickers.size(), 30); i++) {
                            int idx = i + 1;
                            uriBuilder.queryParam("FID_COND_MRKT_DIV_CODE_" + idx, "J");
                            uriBuilder.queryParam("FID_INPUT_ISCD_" + idx, tickers.get(i));
                        }
                        return uriBuilder.build();
                    })
                    .header("tr_id", "FHKST11300006")
                    .header("custtype", "P")
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {
                    });

            response = requireSuccessfulResponse(response, "멀티 종목 시세 조회", String.join(",", tickers));
            return (response.output() != null) ? response.output() : Collections.emptyList();
        });
    }

    /**
     * 주식 기간별 시세(일/주/월/년)
     */
    @Override
    public List<KisDailyPriceDetail> fetchDailyPrices(Stock stock, LocalDate startDate, LocalDate endDate) {
        return fetchDailyPrices(stock, startDate, endDate, RAW_PRICE_FLAG);
    }

    @Override
    public List<KisDailyPriceDetail> fetchAdjustedDailyPrices(Stock stock, LocalDate startDate, LocalDate endDate) {
        return fetchDailyPrices(stock, startDate, endDate, ADJUSTED_PRICE_FLAG);
    }

    private List<KisDailyPriceDetail> fetchDailyPrices(Stock stock, LocalDate startDate,
            LocalDate endDate, String adjustmentFlag) {
        String path = "/uapi/domestic-stock/v1/quotations/inquire-daily-itemchartprice";
        String ticker = stock.getTicker();
        return executeWithRetry(() -> {
            KisPriceResponse<KisStockInfo, List<KisDailyPriceDetail>> response = kisApiClient.get()
                    .uri(uriBuilder -> uriBuilder
                            .path(path)
                            .queryParam("FID_COND_MRKT_DIV_CODE", "J")
                            .queryParam("FID_INPUT_ISCD", ticker)
                            .queryParam("FID_INPUT_DATE_1", startDate.format(BASIC_ISO_DATE))
                            .queryParam("FID_INPUT_DATE_2", endDate.format(BASIC_ISO_DATE))
                            .queryParam("FID_PERIOD_DIV_CODE", "D")
                            .queryParam("FID_ORG_ADJ_PRC", adjustmentFlag)
                            .build())
                    .header("tr_id", "FHKST03010100")
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {
                    });

            response = requireSuccessfulResponse(response, "주식 시세 조회", ticker);
            return (response.output2() != null) ? response.output2() : Collections.emptyList();
        });
    }

    /** KRX 종목별 투자자 매매 동향을 기준일까지 조회한다. */
    @Override
    public List<KisInvestorTradeByStockDaily> fetchInvestorTradeByStockDaily(Stock stock, LocalDate asOfDate) {
        if (stock == null || asOfDate == null) throw new IllegalArgumentException("Stock and as-of date are required");
        return executeWithRetry(() -> {
            KisPriceResponse<Object, List<KisInvestorTradeByStockDaily>> response = kisApiClient.get()
                    .uri(uriBuilder -> uriBuilder
                            .path("/uapi/domestic-stock/v1/quotations/investor-trade-by-stock-daily")
                            .queryParam("FID_COND_MRKT_DIV_CODE", "J")
                            .queryParam("FID_INPUT_ISCD", stock.getTicker())
                            .queryParam("FID_INPUT_DATE_1", asOfDate.format(BASIC_ISO_DATE))
                            .queryParam("FID_ORG_ADJ_PRC", "")
                            .queryParam("FID_ETC_CLS_CODE", "")
                            .build())
                    .header("tr_id", "FHPTJ04160001")
                    .header("custtype", "P")
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});

            response = requireSuccessfulResponse(response, "종목별 일별 투자자 매매 조회", stock.getTicker());
            return response.output2() == null ? Collections.emptyList() : response.output2();
        });
    }

    /**
     * 국내 업종/지수 기간별 시세
     */
    public List<BenchmarkPriceData> fetchIndexDailyPrices(String indexCode, LocalDate startDate, LocalDate endDate) {
        return executeWithRetry(() -> {
            KisPriceResponse<SectorIndexSummary, List<SectorDailyPrice>> response = kisApiClient.get()
                    .uri(uriBuilder -> uriBuilder
                            .path("/uapi/domestic-stock/v1/quotations/inquire-daily-indexchartprice")
                            .queryParam("FID_COND_MRKT_DIV_CODE", "U")
                            .queryParam("FID_INPUT_DATE_1", startDate.format(BASIC_ISO_DATE))
                            .queryParam("FID_INPUT_DATE_2", endDate.format(BASIC_ISO_DATE))
                            .queryParam("FID_INPUT_ISCD", indexCode)
                            .queryParam("FID_PERIOD_DIV_CODE", "D")
                            .build())
                    .header("tr_id", "FHKUP03500100")
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {
                    });

            response = requireSuccessfulResponse(response, "국내 지수 시세 조회", indexCode);
            int outputSize = response.output2() == null ? 0 : response.output2().size();
            log.info("[KIS 어댑터] 국내 지수 시세 조회 응답 indexCode={}, outputSize={}", indexCode, outputSize);

            if (response.output2() == null || response.output2().isEmpty()) {
                return Collections.emptyList();
            }

            return response.output2().stream()
                    .filter(price -> price.baseDate() != null)
                    .filter(price -> !price.baseDate().isBefore(startDate) && !price.baseDate().isAfter(endDate))
                    .sorted(Comparator.comparing(BenchmarkPriceData::baseDate).reversed())
                    .map(BenchmarkPriceData.class::cast)
                    .toList();
        });
    }

    @Override
    public List<KisDailySectorDetail> fetchRawIndexDailyPrices(String indexCode, LocalDate startDate, LocalDate endDate) {
        return executeWithRetry(() -> {
            KisPriceResponse<KisDailySectorDetail, List<KisDailySectorDetail>> response = kisApiClient.get()
                    .uri(uriBuilder -> uriBuilder
                            .path("/uapi/domestic-stock/v1/quotations/inquire-daily-indexchartprice")
                            .queryParam("FID_COND_MRKT_DIV_CODE", "U")
                            .queryParam("FID_INPUT_DATE_1", startDate.format(BASIC_ISO_DATE))
                            .queryParam("FID_INPUT_DATE_2", endDate.format(BASIC_ISO_DATE))
                            .queryParam("FID_INPUT_ISCD", indexCode)
                            .queryParam("FID_PERIOD_DIV_CODE", "D")
                            .build())
                    .header("tr_id", "FHKUP03500100")
                    .header("custtype", "P")
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});
            response = requireSuccessfulResponse(response, "국내 지수 시세 조회", indexCode);
            return response.output2() == null ? Collections.emptyList() : response.output2();
        });
    }

    /**
     * 해외 지수 일자별 시세 조회
     */
    @Override
    public List<BenchmarkPriceData> fetchOverseasIndexDailyPrices(String indexCode, LocalDate startDate, LocalDate endDate) {
        LocalDate queryStartDate = startDate.minusDays(OVERSEAS_INDEX_KR_HOLIDAY_LOOKBACK_DAYS);
        return executeWithRetry(() -> {
            KisPriceResponse<OverseasIndexSummary, List<KisOverseasIndexDailyPrice>> response = kisApiClient.get()
                    .uri(uriBuilder -> uriBuilder
                            .path("/uapi/overseas-price/v1/quotations/inquire-daily-chartprice")
                            .queryParam("FID_COND_MRKT_DIV_CODE", "N")
                            .queryParam("FID_INPUT_ISCD", indexCode)
                            .queryParam("FID_INPUT_DATE_1", queryStartDate.format(BASIC_ISO_DATE))
                            .queryParam("FID_INPUT_DATE_2", endDate.format(BASIC_ISO_DATE))
                            .queryParam("FID_PERIOD_DIV_CODE", "D")
                            .build())
                    .header("tr_id", "FHKST03030100")
                    .header("custtype", "P")
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {
                    });

            response = requireSuccessfulResponse(response, "해외 지수 시세 조회", indexCode);
            int outputSize = response.output2() == null ? 0 : response.output2().size();
            log.info("[KIS 어댑터] 해외 지수 시세 조회 응답 indexCode={}, outputSize={}", indexCode, outputSize);

            if (response.output2() == null || response.output2().isEmpty()) {
                return Collections.emptyList();
            }

            return response.output2().stream()
                    .filter(price -> price.baseDate() != null)
                    .filter(price -> !price.baseDate().isBefore(startDate) && !price.baseDate().isAfter(endDate))
                    .sorted(Comparator.comparing(KisOverseasIndexDailyPrice::baseDate).reversed())
                    .map(BenchmarkPriceData.class::cast)
                    .toList();
        });
    }

    /** 해외주식 원주가를 기준일부터 과거로 최대 100거래일 조회한다. */
    @Override
    public List<KisOverseasStockDailyPrice> fetchOverseasStockDailyPrices(Stock stock, LocalDate baseDate) {
        if (stock == null || baseDate == null) throw new IllegalArgumentException("Stock and base date are required");
        String exchangeCode = overseasExchangeCode(stock.getMarketType());
        return executeWithRetry(() -> {
            KisPriceResponse<Object, List<KisOverseasStockDailyPrice>> response = kisApiClient.get()
                    .uri(uriBuilder -> uriBuilder
                            .path("/uapi/overseas-price/v1/quotations/dailyprice")
                            .queryParam("AUTH", "")
                            .queryParam("EXCD", exchangeCode)
                            .queryParam("SYMB", stock.getTicker())
                            .queryParam("GUBN", "0")
                            .queryParam("BYMD", baseDate.format(BASIC_ISO_DATE))
                            .queryParam("MODP", "0")
                            .build())
                    .header("tr_id", "HHDFS76240000")
                    .header("custtype", "P")
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});

            response = requireSuccessfulResponse(response, "해외주식 일별 시세 조회", stock.getTicker());
            return response.output2() == null ? Collections.emptyList() : response.output2();
        });
    }

    private static String overseasExchangeCode(MarketType marketType) {
        return switch (marketType) {
            case NASDAQ -> "NAS";
            case NYSE -> "NYS";
            case AMEX -> "AMS";
            default -> throw new IllegalArgumentException("Unsupported overseas stock market: " + marketType);
        };
    }

    /**
     * 국내기관_외국인 매매종목가집계.
     * 조회 조건은 랭킹 코드만 사용하며 추가 ticker/baseDate 파라미터는 사용하지 않는다.
     * code: 0 = 순매수상위, 1 = 순매도상위
     */
    public List<InvestorTradeDetail> fetchForeignInstitutionData(String code) {
        return executeWithRetry(() -> {
            KisResponse<List<InvestorTradeDetail>> response = kisApiClient.get()
                    .uri(uriBuilder -> uriBuilder
                            .path("/uapi/domestic-stock/v1/quotations/foreign-institution-total")
                            .queryParam("FID_COND_MRKT_DIV_CODE", "V")
                            .queryParam("FID_COND_SCR_DIV_CODE", "16449")
                            .queryParam("FID_INPUT_ISCD", "0000")
                            .queryParam("FID_DIV_CLS_CODE", "1")
                            .queryParam("FID_RANK_SORT_CLS_CODE", code)
                            .queryParam("FID_ETC_CLS_CODE", "0")
                            .build())
                    .header("tr_id", "FHPTJ04400000")
                    .header("custtype", "P")
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {
                    });

            response = requireSuccessfulResponse(response, "국내기관 외국인 매매종목가 집계", "0000");
            return (response.output() != null) ? response.output() : Collections.emptyList();
        });
    }

    private <T> T requireSuccessfulResponse(T response, String operation, String targetId) {
        if (response == null) {
            throw new KisApiException(null, null, "%s 응답이 비어 있습니다. (대상: %s)".formatted(operation, targetId));
        }

        String rtCd = null;
        String msgCd = null;
        String msg1 = null;

        if (response instanceof KisPriceResponse<?, ?> priceResponse) {
            rtCd = priceResponse.rtCd();
            msgCd = priceResponse.msgCd();
            msg1 = priceResponse.msg1();
        } else if (response instanceof KisResponse<?> baseResponse) {
            rtCd = baseResponse.rtCd();
            msgCd = baseResponse.msgCd();
            msg1 = baseResponse.msg1();
        }

        if (rtCd != null && !"0".equals(rtCd)) {
            log.error("[KIS 어댑터] {} 실패 (대상: {}, rtCd: {}, msgCd: {}, msg1: {})",
                    operation, targetId, rtCd, msgCd, msg1);
            throw KisApiException.from(rtCd, msgCd, msg1);
        }
        return response;
    }

    private <T> T executeWithRetry(Supplier<T> supplier) {
        return Retry.decorateSupplier(kisRetry, () -> kisRateLimiter.executeSupplier(() -> {
            // [Rate Limit 방어] 물리적인 미세 지연을 추가하여 트래픽 피크를 방지 (50ms = 초당 최대 20건 수준으로 자연스럽게 분산)
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return supplier.get();
        })).get();
    }
}
