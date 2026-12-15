# 5~6단계 운영 근접 k6 부하 테스트 결과 요약 (`20261215-130237+0900`)

- **실행 ID**: `20261215-130237+0900` ([manifest.md](manifest.md) 참고)
- **대상 API SHA**: `a2df80e1ccd72d0929d234814d585a3e22d7022c` (`origin/main`)
- **데이터 규모**: `stock` 4,418 / `stock_price_daily` 897,392 / `stock_investor_trade_daily` 11,666,096 / `index_daily` 18,743 (`2025-12-01`~`2026-12-11`, 전수 `FINAL`)

---

## 1. 예비 정확성 게이트 (`K6_MODE=quick` + DB 오라클)

본 부하 진입 전 6개 시나리오 모두 독립 DB 오라클 대조 및 `K6_MODE=quick`(1 VU · 10s, `structural` 모드)을 통과했습니다.
- `market-indexes`: 7개 지수, `2026-12-11`, `checks 100%`, `contract_failures=0`
- `stock-supply-ranking`: `effectiveDate=2026-12-11`, 기관 10 + 외국인 10, `checks 100%`, `contract_failures=0`
- `stock-price-history` (`005930`, `1Y`): `2026-12-11` 종가 `175,900.0` DB 일치, `checks 100%`, `contract_failures=0`
- `analysis-valuation` (`995001`): `COMPLETE`, 평가총액 `21,648,000.0` DB 일치, `checks 100%`, `contract_failures=0`
- `backtest-heavy` (`LUMP_SUM` / `DCA`, `KOSPI`, 1년, 1,000만 원): `256`거래일(`cagr=33.5367` / `xirr=-22.7195`), `checks 100%`, `contract_failures=0`

---

## 2. 기준선 측정 결과 (Cold vs Warm 3회 중앙값·범위)

> 참고: k6 `--summary-export` 기본 출력은 `avg`, `min`, `med`, `p(90)`, `p(95)`, `max`를 제공하며 `p(99)`는 별도 출력되지 않습니다. 모든 시나리오에서 `max` 자체가 기준선 `p99` 상한(읽기 `1,500ms`, 백테스트 `8,000ms`)을 크게 하회했는지 여부로 함께 판정했습니다(`stock-supply-ranking` `cold` 첫 요청 제외).

| 시나리오 | 단계 / VU | 요청 수 | RPS (Warm 중앙) | `http_req_failed` | `checks` / 계약 위반 | `Cold` `p95` (`max`) | `Warm` 3회 `p95` 중앙값 (범위) | `Warm` 3회 `max` 중앙값 (범위) | 기준 판정 |
|---|---|---|---|---|---|---|---|---|---|
| `market-indexes` | `standard` (10→30 VU, 5m) | 4,403~4,407 | `14.68` | `0.00%` | `100%` / `0건` | `2.533ms` (`10.560ms`) | **`2.135ms`** (`2.122..2.139ms`) | `3.456ms` (`3.283..3.629ms`) | **PASS** (`p95<800ms`, `max<1,500ms`) |
| `stock-supply-ranking` | `standard` (10→30 VU, 5m) | 4,406~4,410 | `14.66` | `0.00%` | `100%` / `0건` | `2.111ms` (`3,282.139ms`) | **`2.081ms`** (`2.076..2.085ms`) | `3.125ms` (`2.900..29.912ms`) | **PASS** (Warm `p95<800ms`, Cold tail 주의) |
| `stock-price-history` (`005930`, 1Y) | `standard` (10→30 VU, 5m) | 4,374~4,375 | `14.57` | `0.00%` | `100%` / `0건` | `8.650ms` (`22.770ms`) | **`8.223ms`** (`8.157..8.252ms`) | `21.311ms` (`13.703..30.005ms`) | **PASS** (`p95<800ms`, `max<1,500ms`) |
| `analysis-valuation` (`995001`) | `standard` (10→30 VU, 5m) | 4,369~4,371 | `14.54` | `0.00%` | `100%` / `0건` | `13.543ms` (`30.456ms`) | **`13.342ms`** (`12.593..13.644ms`) | `29.802ms` (`19.575..30.932ms`) | **PASS** (`p95<800ms`, `max<1,500ms`) |
| `backtest-lump-sum` (`KOSPI`, 1Y) | `heavy` (3 VU, 3m × 3) | 510~511 | `2.82` | `0.00%` | `100%` / `0건` | `N/A` (3회 순차) | **`66.019ms`** (`63.196..72.781ms`) | `80.948ms` (`77.678..93.544ms`) | **PASS** (`p95<5,000ms`, `max<8,000ms`) |
| `backtest-dca` (`KOSPI`, 1Y) | `heavy` (3 VU, 3m × 3) | 510~511 | `2.83` | `0.00%` | `100%` / `0건` | `N/A` (3회 순차) | **`65.496ms`** (`60.837..67.493ms`) | `92.211ms` (`84.741..94.879ms`) | **PASS** (`p95<5,000ms`, `max<8,000ms`) |

---

## 3. 동일 시간축 시스템 · DB · Redis 관측 요약 (`921` 샘플, 5초 주기)

| 시나리오 | API CPU (avg / max) | API Mem max | JVM Used max | PG CPU max | PG Active max / Lock waits | PG Buffer Hit min | Hikari Active / Pending / Timeout | Redis Hit Ratio |
|---|---|---|---|---|---|---|---|---|
| `market-indexes` | `4.8%` / `32.3%` | `31.0%` | `473.4 MiB` | `3.2%` | `1` / `0` | `97.69%` | `0` / `0` / `0` | `99.93~99.94%` |
| `stock-supply-ranking` | `3.4%` / `14.1%` | `31.2%` | `477.9 MiB` | **`100.4%`** (Cold miss 시) | `2` / `0` | `97.48%` | `1` / `0` / `0` | `99.94~99.95%` |
| `stock-price-history` | `9.4%` / `44.2%` | `31.8%` | `478.8 MiB` | `12.9%` | `3` / `0` | `97.48%` | `2` / `0` / `0` | `99.95%` |
| `analysis-valuation` | `5.4%` / `27.8%` | `32.1%` | `486.2 MiB` | `28.4%` | `4` / `0` | `97.65%` | `3` / `0` / `0` | `99.95~99.96%` |
| `backtest-lump-sum` | `12.9%` / `36.6%` | `32.3%` | `490.5 MiB` | `12.2%` | `3` / `0` | `98.24%` | `3` / `0` / `0` | `99.96%` |
| `backtest-dca` | `11.4%` / `22.1%` | `32.4%` | `495.6 MiB` | `10.7%` | `3` / `0` | `98.33%` | `3` / `0` / `0` | `99.95%` |

*(원본 CSV: [k6/summary.csv](k6/summary.csv), [metrics/system_metrics.csv](metrics/system_metrics.csv))*

---

## 4. 첫 병목 분석 및 후속 튜닝 과제

1. **식별된 첫 병목 — `stock-supply-ranking` Cold Cache Miss 시 DB/CPU 스파이크 (`max = 3,282~3,710ms`, PG CPU `100.4%`)**:
   - `EXPLAIN (ANALYZE, BUFFERS)` 상 1,166만 행 테이블 `stock_investor_trade_daily`에서 `idx_investor_rank` 인덱스 사용 후에도 `GROUP BY stock_id HAVING COUNT(DISTINCT investor_type) = 1` 때문에 당일 3,693건 전체 `Bitmap Heap Scan` (`3,716` shared reads) + `Sort` (`41.34ms` warm cache 기준)가 발생하며, Redis `FLUSHDB` 직후 동시 요청(Stampede) 및 후속 단가 조회가 겹칠 때 Cold 최악 응답이 **`3.28~3.71초`**까지 상승했습니다.
   - 반면 Redis 캐시가 적중하는 Warm 구간에서는 `p95 = 2.081ms`로 가장 빠릅니다.
   - **권장 후속 과제**: (1) 일일 KR 배치 완료 직후 또는 기동 시 Redis 캐시 사전 워밍(Cache Warmer) 또는 `@Cacheable(..., sync = true)` / 분산 락 기반 Cache Stampede 방지, (2) 단일 투자자 유형(`FOREIGN` / `INSTITUTION_TOTAL`) 분기 시 불필요한 `GROUP BY` 제거.
2. **비캐시 DB 조회 및 백테스트 연산 여유**:
   - `stock-price-history` (`1Y`)는 `idx_stock_price_history` 인덱스 스캔(`0.818ms`) 기반으로 30 VU에서도 `p95 = 8.223ms`, Hikari 활성 커넥션 최대 `2/20`으로 안정적이었습니다.
   - 5종목 1년 일별 `backtest` (`LUMP_SUM` / `DCA`)는 `p95 = 65~66ms`, `max < 95ms`, Hikari 활성 커넥션 최대 `3/20`, JVM heap 최대 `495.6MiB`로 높은 여유를 보였습니다.

---

## 5. 해석 원칙 및 주의사항

- 본 보고서는 **실데이터 규모(3,693 KR 종목 + 74 지수, ~1,350만 시계열·수급 행)**에서 최초로 측정한 독립 기준선이며, 기존 6종목 합성 fixture 결과와 직접 `%` 개선율로 비교하지 않습니다.
- 읽기 30 VU 및 백테스트 3 VU 통과는 **해당 시나리오·포트폴리오(5종목 1년) 조건에서의 기준선 검증**이며, 미확정 운영 실트래픽에 대한 최대 수용량(SLA) 보장으로 해석하지 않습니다.
- 테스트 전 구간 동안 운영 스택(`stockwellness-api-green`, `stockwellness-postgres`, `stockwellness-redis`)은 완전 격리되어 오류 `0건`을 유지했습니다.
