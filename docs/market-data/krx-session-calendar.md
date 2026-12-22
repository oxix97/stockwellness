# KRX regular session maintenance

## Session contract

The calendar source `CTCA0903R` provides whether a requested date is a business day; it does not return session hours. The application combines that date fact with the KRX regular-equity session schedule and stores the result in `trading_calendar`.

- Ordinary KRX regular session: 09:00–15:30 Asia/Seoul.
- Verified New Year opening dates: 2025-01-02, 2026-01-02, and 2027-01-04 open at 10:00 and close at 15:30.
- Verified CSAT sessions: 2025-11-13 and 2026-11-19 opened at 10:00 and closed at 16:30.
- Pending CSAT session: 2027-11-18 (2028학년도 수능). KRX has not announced its hours, so this date is listed in `KRX_HOURS_PENDING_DATES`. As a lookahead row it is skipped with a warning; as the requested `baseDate` an open day fails closed.
- The KR market-data schedule runs at 16:45 Asia/Seoul so these verified delayed-close sessions are complete before collection starts.
- Closed dates store no session hours.
- Open-date hours are enabled only for the reviewed 2025–2027 schedule. When a `CTCA0903R` response includes `2028+` lookahead rows (`date.getYear() > 2027 && !date.equals(baseDate)`), format and duplicate validation still run, and those unreviewed future-year rows are skipped instead of persisted. Any KIS `Y` result outside 2025–2027 that is not skipped as a `2028+` lookahead row (for example, a direct `2028+` `baseDate` request or a pre-2025 open day) fails closed until the corresponding annual KRX schedule and special sessions have been reviewed.

The application must keep one-off schedules explicit. Do not apply ordinary hours to an opening day without checking the annual exchange notice. KIS holiday success is evidence for the business-day flag only, not session-hour evidence.

Sources:

- [KRX KOSDAQ regular session and holidays](https://regulation.krx.co.kr/contents/RGL/03/03020401/RGL03020401.jsp)
- [KRX market hours and holidays](https://regulation.krx.co.kr/contents/RGL/03/03010100/RGL03010100T1.jsp)
- [KRX 2025 opening-day schedule notice, reproduced by Next Securities](https://www.next-securities.com/board/boardDetail.do?bbsCategory=NT01&bbsId=BBSMSTR_000000000240&content=4000383&nttId=11656)
- [KRX 2026 opening-day schedule notice, reproduced by Korea Investment & Securities](https://m.koreainvestment.com/main/customer/notice/Notice.jsp?cmd=TF04ga000002&num=45922)
- [KRX 2025 CSAT session notice, reproduced by Yuanta Securities](https://www.myasset.com/myasset/customer/notice/CU_0201000_P2.cmd?SEQ=202511100903560000000004&gubun=norNotice)
- [KRX 2026 CSAT session notice, reproduced by Yuanta Securities](https://02.myasset.com/myasset/customer/notice/CU_0201000_P2.cmd?SEQ=202611131405580000000004&gubun=norNotice)
- KRX 2027 opening-day schedule notice (announced 2026-12-17), as reported by [eToday](https://www.etoday.co.kr/news/view/2662324), [BizWatch](https://news.bizwatch.co.kr/article/market/2026/12/17/0004), and [News1](https://www.news1.kr/finance/general-stock/6389938). Reviewed 2026-12-22. The KRX original and a brokerage reproduction were not found at review time, so this entry rests on press reports of the KRX announcement.

## Pending: 2027-11-18 CSAT

Resolve this before 2027-11-18. The 2026 notice was published on 2026-11-13, six days before the session, so check from early November 2027. Move the date from `KRX_HOURS_PENDING_DATES` to `KRX_SESSION_OVERRIDES` with the announced hours, add the regression test, and deploy.

The batch rechecks the most recent 14 calendar days on every run (`CALENDAR_LOOKBACK_DAYS`). If the hours are still missing after 2027-11-18, later sessions are blocked as well, not only that day.

## Update procedure

When a new annual opening schedule becomes available:

1. Review the KRX annual operating schedule and special-session notice.
2. Add an explicit date override for each delayed or early session.
3. Add a regression test for the date, timezone offset, and close time.
4. Record the source and review date here.

If an extraordinary schedule change is announced after this review, update the calendar before collecting that session.
