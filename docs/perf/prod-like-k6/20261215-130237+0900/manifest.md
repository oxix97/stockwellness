# Stage 5~6 실행 환경 Manifest (`20261215-130237+0900`)

- **실행 ID**: `20261215-130237+0900`
- **실행 일시**: `2026-12-15 13:02:37 KST` ~ `14:52:26 KST` (`04:02:37Z` ~ `05:52:26Z`)
- **대상 환경**: `an2p-mini` 격리 네트워크 `stockwellness-stage2-net` (`http://stage2-api:8080`) — 운영 스택(`stockwellness-api-green`, `stockwellness-postgres`, `stockwellness-redis`, `stockwellness-kafka`) 완전 격리

---

## 1. 소프트웨어 · 이미지 버전

| 항목 | 버전 / 식별자 |
|---|---|
| **API Git SHA** | `a2df80e1ccd72d0929d234814d585a3e22d7022c` (`origin/main`) |
| **API 이미지 Digest** | `ghcr.io/oxix97/stockwellness-api@sha256:22d078bcdd59f89ecb66890c4ccd7b709e418df9fb05a558fabffe357808f897` |
| **Java Runtime** | OpenJDK Temurin `21.0.13.1+2-LTS` (`-XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0 -Dspring.profiles.active=prod`) |
| **PostgreSQL** | `postgres:15-alpine` (`PostgreSQL 15.16` x86_64) |
| **Redis** | `redis:7-alpine` (`Redis 7.4.8`) |
| **k6** | `grafana/k6:latest` (`k6 v2.4.0`, `dd9395906d`, `go1.27.3`, `linux/amd64`) |
| **캐시 네임스페이스** | `STOCKWELLNESS_CACHE_NAMESPACE=stage5-k6-v1` |
| **외부 호출 차단** | `KIS_APP_KEY=disabled`, `KIS_APP_SECRET=disabled`, `OPENAI_API_KEY=disabled`, `AI_ENABLED=false`, OAuth `disabled`, `stage2-batch` 중지 |

---

## 2. 호스트 · 컨테이너 사양

| 대상 | 사양 / 제한 |
|---|---|
| **호스트 (`an2p-mini`)** | `AMD Ryzen 5 5625U` (`12 vCPU`), `15 GiB RAM`, `4.0 GiB Swap` |
| **`stage2-api`** | `mem_limit: 2GiB` (`2,147,483,648`), `cpus: 4.0` (`4,000,000,000`), HikariCP `maximum-pool-size=20`, `minimum-idle=10` (운영 `api-green`은 호스트 무제한; 차이 명시) |
| **`stage2-postgres`** | `mem_limit: 2GiB`, `/dev/shm` `64MB` (`prod-pg` 동일), `max_connections=100`, `shared_buffers=128MB`, `effective_cache_size=4GB`, `work_mem=4MB` |
| **`stage2-redis`** | `mem_limit: 256MiB`, `--save "" --appendonly no` |

---

## 3. 스냅샷 식별자 · 행 수 · 인덱스

- **원천 덤프**: `stage2-option-b-full.dump` (`SHA-256`: `c2a82c474526683fb909f2ccb877da9dffc4964e92b43c3aaea4ed62b9146066`)
- **스냅샷 정제 범위**: `2025-12-01` ~ `2026-12-11` 전수 `FINAL` (`non_final = 0`, `2026-12-14` 부분 적재 제거 후 `VACUUM ANALYZE` 완료)
- **실제 회원 데이터**: `0건` (전용 합성 회원 `995001` 및 5종목 포트폴리오 `995001`만 시드)

| 테이블 | 행 수 | 비고 |
|---|---|---|
| `stock` | `4,418` | 전수 마스터 |
| `stock_price_daily` | `897,392` | `2025-12-01..2026-12-11`, `FINAL` 100% |
| `stock_price_adjustment` | `897,392` | `PROVIDER_ADJUSTED` |
| `stock_investor_trade_daily` | `11,666,096` | `2025-12-01..2026-12-11`, `FINAL` 100% |
| `index_series` | `74` | 국내 71 + 해외 3 |
| `index_daily` | `18,743` | `2025-12-01..2026-12-11`, `FINAL` 100% |
| `portfolio` / `portfolio_item` | `1` / `5` | `995001`: `005930`, `000660`, `035420`, `005380`, `068270` (`2025-12-01`) |

- 주요 인덱스 목록 및 `EXPLAIN (ANALYZE, BUFFERS)` 원문: [sql/explain-analyze.txt](sql/explain-analyze.txt)
- k6 스크립트 `SHA-256` 체크섬(41개 `.js`): [k6/scripts-sha256.txt](k6/scripts-sha256.txt)
