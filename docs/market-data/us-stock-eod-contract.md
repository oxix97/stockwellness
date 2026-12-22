# 미국 종목 EOD 공급 계약 (KIS `HHDFS76240000`)

상태: **실응답 미확인.** 아래 "확인할 항목"이 끝나기 전에는 수집기를 구현하거나 값을 저장하지 않는다. 추적 이슈는 #19다.

## 문서로 확인한 내용

출처: KIS 공식 예제 [`open-trading-api/examples_llm/overseas_stock/dailyprice`](https://github.com/koreainvestment/open-trading-api/tree/f098dc73cd418042d74f3c09c8dc6b80ee50f6a0/examples_llm/overseas_stock/dailyprice) (커밋 `f098dc73`, 2026-12-22 확인)

- 경로: `GET /uapi/overseas-price/v1/quotations/dailyprice`, TR `HHDFS76240000`

| 파라미터 | 값 |
|---|---|
| `AUTH` | 빈 값 |
| `EXCD` | `NAS`(나스닥), `NYS`(뉴욕), `AMS`(아멕스) |
| `SYMB` | 티커 (예: `AAPL`) |
| `GUBN` | `0` 일, `1` 주, `2` 월 |
| `BYMD` | 조회 기준일 `YYYYMMDD`. 비우면 오늘 |
| `MODP` | 수정주가 `0` 미반영, `1` 반영 |

| 응답 필드 | 공식 예제의 설명 |
|---|---|
| `zdiv` | 소수점 자리수 |
| `nrec` | 전일종가 |
| `xymd` | 일자 |
| `open`, `high`, `low`, `clos` | 시가, 고가, 저가, 종가 |
| `tvol`, `tamt` | 거래량, 거래대금 |

## 수집 대상과 거래소

KIS 해외 종목 마스터 `NASMST.COD`, `NYSMST.COD`, `AMSMST.COD`(2026-12-22 내려받음)에서 30종목 모두 거래소 한 곳에만 있고 통화가 `USD`인 것을 확인했다.

| `EXCD` | 저장 시장 | 달력 | 종목 |
|---|---|---|---|
| `NAS` | `NASDAQ` | `NASDAQ` | ETF: QQQ, TLT / 주식: AAPL, MSFT, NVDA, AMZN, GOOGL, META, TSLA, AVGO, COST, NFLX, WMT |
| `NYS` | `NYSE` | `NYSE` | JPM, V, MA, LLY, XOM, JNJ, PG, HD, KO |
| `AMS` | `AMEX` | `NYSE` | ETF: SPY, VOO, VTI, DIA, IWM, SCHD, AGG, GLD |

KIS는 NYSE Arca 상장 ETF를 `AMS`로 분류한다. 상장 거래소가 바뀔 수 있으므로 목록을 구현할 때 마스터와 다시 대조한다.

## 확인할 항목

공식 예제에는 아래 내용이 없다. 실응답으로 확정하고 이 문서에 결과를 적는다.

| 항목 | 확인 방법 | 확정할 수 없을 때 |
|---|---|---|
| 1회 건수와 다음 페이지 요청 방법 | 첫 응답의 행 수, `tr_cont`, 가장 오래된 날짜를 `BYMD`로 넣은 재조회 | 252거래일 적재를 구현하지 않음 |
| 정규장 종가 여부 | `clos`를 거래소 공식 종가와 대조 | **구현 중단** |
| 가격 소수 자릿수 | 전체 행에서 5자리 이상 값 확인 (`scaled()`는 4자리를 넘으면 예외) | **구현 중단** |
| `tvol`, `tamt` 단위 | `tamt / tvol`이 당일 저가와 고가 사이인지 확인 | 거래대금을 저장하지 않고 **구현 중단** |
| `MODP=1`의 반영 범위 | 분할·배당락 전후의 원주가와 수정주가 비교 | 수정주가를 저장하지 않음 |
| 휴장일·미래 날짜 행 | 반환 날짜를 `UsMarketCalendar`와 대조 | 범위 밖 행을 거부 |

## 최소 호출 목록

실제 호출은 승인받은 뒤 실행한다. 총 9회이며 일별 시세 조회만 포함한다.

| # | 종목 | 거래소 | `BYMD` | `MODP` | 목적 |
|---|---|---|---|---|---|
| 1~2 | `AAPL` | `NAS` | 직전 완료 거래일 | `0`, `1` | 나스닥 형식, 배당 반영 여부 |
| 3 | `AAPL` | `NAS` | 1번 응답의 가장 오래된 날짜 | `0` | 다음 페이지와 경계 중복 |
| 4~5 | `JPM` | `NYS` | 직전 완료 거래일 | `0`, `1` | 뉴욕 형식 |
| 6~7 | `SPY` | `AMS` | 직전 완료 거래일 | `0`, `1` | 아멕스 분류 ETF 형식 |
| 8~9 | `NVDA` | `NAS` | `20240614` | `0`, `1` | 2024-06-10 10대 1 분할 반영 |

## 보관 기준

- `KIS_EVIDENCE_CAPTURE_DIRECTORY`를 설정한 격리 환경에서 호출하면 응답 본문과 요청 메타데이터가 저장된다. 인증 헤더는 저장하지 않는다.
- 저장소에는 `stockwellness-core/src/test/resources/kis/source-contract/`에 필요한 행만 추리고, 원본 SHA-256을 함께 적는다.
- 앱 키, 앱 시크릿, 토큰, 계좌번호는 fixture와 문서에 넣지 않는다.
