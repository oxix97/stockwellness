package org.stockwellness.adapter.in.scheduler;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.stockwellness.application.service.portfolio.AdvisorOrchestrator;

@Slf4j
@Component
@RequiredArgsConstructor
public class StockwellnessScheduler {

    private final AdvisorOrchestrator advisorOrchestrator;
    private final MarketDataBatchOrchestrator marketDataBatchOrchestrator;

    /**
     * 평일(월-금) 16:45 KST에 실행되는 단일 정규 KRX EOD 스케줄.
     * 정규장(15:30 KST 종료) 및 수능일(16:30 KST 종료) 모두 거래 종료 후
     * 종목 시세, 투자자별 매매동향(kisEodInvestorTradeSyncJob), 지수, 파생 지표를 일괄 동기화합니다.
     */
    @Scheduled(cron = "0 45 16 * * MON-FRI", zone = "Asia/Seoul")
    public void runDailyFullSync() {
        runMarketSync("KR");
    }

    /**
     * 평일(월-금) 17:00 ET에 실행되는 미국 시장(해외 지수) EOD 스케줄.
     * NYSE/NASDAQ 정규장 종료(16:00 ET) 이후 KIS 해외 지수(.DJI) EOD 게시 지연을 고려해 1시간 버퍼를 둡니다.
     */
    @Scheduled(cron = "0 0 17 * * MON-FRI", zone = "America/New_York")
    public void runDailyUsMarketSync() {
        runMarketSync("US");
    }

    private void runMarketSync(String market) {
        try {
            marketDataBatchOrchestrator.runScheduled(market);
        } catch (RuntimeException exception) {
            log.error("Canonical market-data schedule failed. market={}", market, exception);
            throw exception;
        }
    }

    /**
     * 매주 일요일 오후 6시에 모든 포트폴리오에 대한 AI 리밸런싱 조언을 생성합니다.
     */
    @Scheduled(cron = "0 0 18 * * SUN", zone = "Asia/Seoul")
    public void runAiAdvisorRebalancing() {
        log.info(">>> 주간 AI 어드바이저 리밸런싱 오케스트레이션 시작...");
        try {
            advisorOrchestrator.runAllPortfolios();
            log.info(">>> 주간 AI 어드바이저 리밸런싱 완료.");
        } catch (Exception e) {
            log.error(">>> AI 어드바이저 리밸런싱 실행 실패: {}", e.getMessage(), e);
        }
    }
}
