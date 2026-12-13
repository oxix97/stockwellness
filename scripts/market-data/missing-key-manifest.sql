-- Read-only Missing Key Manifest for KIS EOD Market Data Backfill (Stage 2 / #328)
--
-- Usage:
--   psql -X -v ON_ERROR_STOP=1 -v start_date='2025-11-04' -v end_date='2026-11-13' \
--     -f scripts/market-data/missing-key-manifest.sql
--
-- Notes:
--   * Pure read-only SELECT queries only (no DDL/DML/temp tables).
--   * Active KR stock universe matches StockPriceBatchTargetQuery:
--     status = 'ACTIVE', market_code/market_type IN ('KOSPI','KOSDAQ'),
--     group_code IN ('ST','EF','EN'), ticker BETWEEN '000000' AND '999999'.
--   * Index universe matches NewMarketDataBatchConfig / NewMarketDataSyncService:
--     KR active canonical KIS PRICE/NONE KRW (MARKET/SECTOR) -> FHKUP03500100 (50-day window)
--     US active canonical KIS PRICE/NONE USD (SPX/NYSE, NDX/NASDAQ, .DJI/NYSE) -> FHKST03030100 (50-day window)
--     US COMP / SOX (and any non-supported US KIS series) -> UNSUPPORTED (0 KIS calls)
--   * Investor types match all 13 InvestorSourceType enum values in stock_investor_trade_daily.

-- ============================================================================
-- 1. Trading Calendar Coverage Check
-- ============================================================================
WITH params AS (
    SELECT
        :'start_date'::date AS start_date,
        :'end_date'::date   AS end_date
),
target_markets AS (
    SELECT unnest(ARRAY['KOSPI', 'KOSDAQ', 'NYSE', 'NASDAQ']) AS market_code
),
date_span AS (
    SELECT gs::date AS cal_date
    FROM params p,
         generate_series(p.start_date, p.end_date, interval '1 day') AS gs
),
calendar_stats AS (
    SELECT
        tm.market_code,
        COUNT(ds.cal_date) AS expected_calendar_days,
        COUNT(tc.trade_date) AS calendar_rows_present,
        COUNT(*) FILTER (WHERE tc.is_trading_day IS TRUE) AS open_trading_days,
        COUNT(*) FILTER (WHERE tc.is_trading_day IS FALSE) AS closed_days,
        COUNT(*) FILTER (WHERE tc.trade_date IS NULL) AS missing_calendar_days
    FROM target_markets tm
    CROSS JOIN date_span ds
    LEFT JOIN trading_calendar tc
      ON tc.market_code = tm.market_code
     AND tc.trade_date = ds.cal_date
    GROUP BY tm.market_code
)
SELECT
    p.start_date,
    p.end_date,
    cs.market_code,
    cs.expected_calendar_days,
    cs.calendar_rows_present,
    cs.open_trading_days,
    cs.closed_days,
    cs.missing_calendar_days
FROM params p
CROSS JOIN calendar_stats cs
ORDER BY cs.market_code;

-- ============================================================================
-- 2. Classification Summary (PRESENT / MISSING / OUT_OF_RANGE / UNSUPPORTED)
--    & Estimated Remaining KIS API Calls
-- ============================================================================
WITH params AS (
    SELECT
        :'start_date'::date AS start_date,
        :'end_date'::date   AS end_date
),
open_calendar AS (
    SELECT
        tc.market_code,
        tc.trade_date
    FROM trading_calendar tc
    CROSS JOIN params p
    WHERE tc.trade_date BETWEEN p.start_date AND p.end_date
      AND tc.is_trading_day = true
),
expected_investor_types AS (
    SELECT ARRAY[
        'FOREIGN',
        'INSTITUTION_TOTAL',
        'INDIVIDUAL',
        'FINANCIAL_INVESTMENT',
        'INSURANCE',
        'TRUST',
        'PRIVATE_FUND',
        'BANK',
        'PENSION',
        'MERCHANT_BANK',
        'OTHER_ORGANIZATION',
        'OTHER_CORPORATE',
        'OTHER'
    ]::text[] AS types
),
active_kr_stocks AS (
    SELECT
        s.id AS stock_id,
        s.market_code,
        s.ticker,
        s.name,
        s.group_code,
        s.listing_date
    FROM stock s
    WHERE s.status = 'ACTIVE'
      AND s.market_code IN ('KOSPI', 'KOSDAQ')
      AND s.market_type IN ('KOSPI', 'KOSDAQ')
      AND s.group_code IN ('ST', 'EF', 'EN')
      AND s.ticker BETWEEN '000000' AND '999999'
),
stock_sessions AS (
    SELECT
        s.stock_id,
        s.market_code,
        s.ticker,
        s.name,
        s.listing_date,
        oc.trade_date,
        p.start_date,
        p.end_date,
        (s.listing_date IS NULL OR oc.trade_date >= s.listing_date) AS is_listed,
        ((oc.trade_date - p.start_date) / 100) AS win_100d_idx,
        CASE
            WHEN s.listing_date IS NULL OR oc.trade_date >= s.listing_date THEN
                ((ROW_NUMBER() OVER (
                    PARTITION BY s.stock_id, (s.listing_date IS NULL OR oc.trade_date >= s.listing_date)
                    ORDER BY oc.trade_date
                ) - 1) / 30)
            ELSE NULL
        END AS win_30s_idx
    FROM active_kr_stocks s
    JOIN open_calendar oc
      ON oc.market_code = s.market_code
    CROSS JOIN params p
),
stock_raw_rows AS (
    SELECT
        'KR'::text AS market_group,
        ss.market_code,
        'stock_price_daily'::text AS dataset,
        'FHKST03010100:RAW'::text AS source_tr_id,
        ss.stock_id AS entity_id,
        ss.trade_date,
        CASE
            WHEN NOT ss.is_listed THEN 'OUT_OF_RANGE'
            WHEN spd.stock_id IS NOT NULL AND spd.data_status IN ('PROVISIONAL', 'FINAL') THEN 'PRESENT'
            ELSE 'MISSING'
        END AS status,
        1::bigint AS key_count,
        ss.win_100d_idx AS window_idx
    FROM stock_sessions ss
    LEFT JOIN stock_price_daily spd
      ON spd.stock_id = ss.stock_id
     AND spd.trade_date = ss.trade_date
     AND spd.quote_scope = 'KRX'
),
stock_adj_rows AS (
    SELECT
        'KR'::text AS market_group,
        ss.market_code,
        'stock_price_adjustment'::text AS dataset,
        'FHKST03010100:ADJUSTED'::text AS source_tr_id,
        ss.stock_id AS entity_id,
        ss.trade_date,
        CASE
            WHEN NOT ss.is_listed THEN 'OUT_OF_RANGE'
            WHEN spa.stock_id IS NOT NULL
             AND spa.adjustment_basis = 'PROVIDER_ADJUSTED'
             AND spa.adjusted_close IS NOT NULL THEN 'PRESENT'
            ELSE 'MISSING'
        END AS status,
        1::bigint AS key_count,
        ss.win_100d_idx AS window_idx
    FROM stock_sessions ss
    LEFT JOIN stock_price_adjustment spa
      ON spa.stock_id = ss.stock_id
     AND spa.trade_date = ss.trade_date
     AND spa.quote_scope = 'KRX'
),
investor_agg AS (
    SELECT
        itd.stock_id,
        itd.trade_date,
        COUNT(*) FILTER (
            WHERE itd.data_status IN ('PROVISIONAL', 'FINAL')
              AND itd.net_quantity IS NOT NULL
              AND itd.net_amount IS NOT NULL
        )::integer AS present_cnt
    FROM stock_investor_trade_daily itd
    CROSS JOIN expected_investor_types eit
    CROSS JOIN params p
    WHERE itd.quote_scope = 'KRX'
      AND itd.trade_date BETWEEN p.start_date AND p.end_date
      AND itd.investor_type = ANY(eit.types)
    GROUP BY itd.stock_id, itd.trade_date
),
stock_investor_rows AS (
    SELECT
        'KR'::text AS market_group,
        ss.market_code,
        'stock_investor_trade_daily'::text AS dataset,
        'FHPTJ04160001'::text AS source_tr_id,
        ss.stock_id AS entity_id,
        ss.trade_date,
        part.status,
        part.key_count::bigint AS key_count,
        ss.win_30s_idx AS window_idx
    FROM stock_sessions ss
    LEFT JOIN investor_agg ia
      ON ia.stock_id = ss.stock_id
     AND ia.trade_date = ss.trade_date
    CROSS JOIN LATERAL (
        SELECT 'OUT_OF_RANGE'::text AS status, 13 AS key_count
        WHERE NOT ss.is_listed
        UNION ALL
        SELECT 'PRESENT'::text AS status, COALESCE(ia.present_cnt, 0) AS key_count
        WHERE ss.is_listed AND COALESCE(ia.present_cnt, 0) > 0
        UNION ALL
        SELECT 'MISSING'::text AS status, 13 - COALESCE(ia.present_cnt, 0) AS key_count
        WHERE ss.is_listed AND COALESCE(ia.present_cnt, 0) < 13
    ) part
),
kr_supported_series AS (
    SELECT
        'KR'::text AS market_group,
        s.calendar_market_code AS market_code,
        'FHKUP03500100'::text AS source_tr_id,
        s.id AS series_id,
        true AS is_supported
    FROM index_series s
    JOIN market_index mi ON mi.id = s.index_id
    WHERE s.provider = 'KIS'
      AND s.is_active = true
      AND s.is_canonical = true
      AND s.return_basis = 'PRICE'
      AND s.dividend_basis = 'NONE'
      AND s.currency = 'KRW'
      AND s.calendar_market_code IN ('KOSPI', 'KOSDAQ')
      AND s.provider_namespace = 'kis.idxcode.' || s.calendar_market_code
      AND mi.kind IN ('MARKET', 'SECTOR')
),
us_supported_series AS (
    SELECT
        'US'::text AS market_group,
        s.calendar_market_code AS market_code,
        'FHKST03030100'::text AS source_tr_id,
        s.id AS series_id,
        true AS is_supported
    FROM index_series s
    JOIN market_index mi ON mi.id = s.index_id
    WHERE s.provider = 'KIS'
      AND s.is_active = true
      AND s.is_canonical = true
      AND s.return_basis = 'PRICE'
      AND s.dividend_basis = 'NONE'
      AND s.currency = 'USD'
      AND s.provider_namespace = 'kis.ovrs.idxcode.N'
      AND mi.kind = 'MARKET'
      AND (
          (s.provider_series_code = 'SPX' AND s.calendar_market_code = 'NYSE')
          OR (s.provider_series_code = 'NDX' AND s.calendar_market_code = 'NASDAQ')
          OR (s.provider_series_code = '.DJI' AND s.calendar_market_code = 'NYSE')
      )
),
us_unsupported_catalog AS (
    SELECT * FROM (VALUES
        ('COMP'::text, 'NASDAQ'::text, -1001::bigint),
        ('SOX'::text,  'NASDAQ'::text, -1002::bigint)
    ) AS v(series_code, default_market_code, fallback_entity_id)
),
us_unsupported_series AS (
    SELECT
        'US'::text AS market_group,
        COALESCE(s.calendar_market_code, cat.default_market_code) AS market_code,
        'FHKST03030100'::text AS source_tr_id,
        COALESCE(s.id, cat.fallback_entity_id) AS series_id,
        false AS is_supported
    FROM us_unsupported_catalog cat
    LEFT JOIN index_series s
      ON s.provider = 'KIS'
     AND s.provider_namespace = 'kis.ovrs.idxcode.N'
     AND s.provider_series_code = cat.series_code
     AND s.is_active = true
     AND s.is_canonical = true
    UNION ALL
    SELECT
        'US'::text AS market_group,
        s.calendar_market_code AS market_code,
        'FHKST03030100'::text AS source_tr_id,
        s.id AS series_id,
        false AS is_supported
    FROM index_series s
    LEFT JOIN us_supported_series uss ON uss.series_id = s.id
    WHERE s.provider = 'KIS'
      AND s.provider_namespace = 'kis.ovrs.idxcode.N'
      AND s.is_active = true
      AND s.is_canonical = true
      AND s.provider_series_code NOT IN ('COMP', 'SOX')
      AND uss.series_id IS NULL
),
all_index_series AS (
    SELECT * FROM kr_supported_series
    UNION ALL
    SELECT * FROM us_supported_series
    UNION ALL
    SELECT * FROM us_unsupported_series
),
index_rows AS (
    SELECT
        ais.market_group,
        ais.market_code,
        'index_daily'::text AS dataset,
        ais.source_tr_id,
        ais.series_id AS entity_id,
        oc.trade_date,
        CASE
            WHEN NOT ais.is_supported THEN 'UNSUPPORTED'
            WHEN idy.series_id IS NOT NULL AND idy.price_status IN ('PROVISIONAL', 'FINAL') THEN 'PRESENT'
            ELSE 'MISSING'
        END AS status,
        1::bigint AS key_count,
        ((oc.trade_date - p.start_date) / 50) AS window_idx
    FROM all_index_series ais
    JOIN open_calendar oc
      ON oc.market_code = ais.market_code
    CROSS JOIN params p
    LEFT JOIN index_daily idy
      ON ais.is_supported
     AND idy.series_id = ais.series_id
     AND idy.trade_date = oc.trade_date
),
all_classified AS (
    SELECT * FROM stock_raw_rows
    UNION ALL
    SELECT * FROM stock_adj_rows
    UNION ALL
    SELECT * FROM stock_investor_rows
    UNION ALL
    SELECT * FROM index_rows
),
entity_window_calls AS (
    SELECT
        market_group,
        market_code,
        dataset,
        source_tr_id,
        status,
        entity_id,
        COUNT(DISTINCT trade_date) AS session_count,
        SUM(key_count) AS key_count,
        CASE
            WHEN status = 'MISSING' THEN COUNT(DISTINCT window_idx)
            ELSE 0
        END AS est_calls
    FROM all_classified
    GROUP BY market_group, market_code, dataset, source_tr_id, status, entity_id
)
SELECT
    market_group,
    market_code,
    dataset,
    source_tr_id,
    status,
    COUNT(DISTINCT entity_id) AS entity_count,
    SUM(session_count) AS session_count,
    SUM(key_count) AS key_count,
    SUM(est_calls) AS est_remaining_kis_calls
FROM entity_window_calls
GROUP BY market_group, market_code, dataset, source_tr_id, status
ORDER BY
    market_group,
    dataset,
    market_code,
    CASE status
        WHEN 'MISSING' THEN 1
        WHEN 'OUT_OF_RANGE' THEN 2
        WHEN 'UNSUPPORTED' THEN 3
        WHEN 'PRESENT' THEN 4
        ELSE 5
    END;

-- ============================================================================
-- 3. Estimated Remaining KIS Calls by TR ID (with Window Size & 10 req/s Floor)
-- ============================================================================
WITH params AS (
    SELECT
        :'start_date'::date AS start_date,
        :'end_date'::date   AS end_date
),
open_calendar AS (
    SELECT
        tc.market_code,
        tc.trade_date
    FROM trading_calendar tc
    CROSS JOIN params p
    WHERE tc.trade_date BETWEEN p.start_date AND p.end_date
      AND tc.is_trading_day = true
),
expected_investor_types AS (
    SELECT ARRAY[
        'FOREIGN',
        'INSTITUTION_TOTAL',
        'INDIVIDUAL',
        'FINANCIAL_INVESTMENT',
        'INSURANCE',
        'TRUST',
        'PRIVATE_FUND',
        'BANK',
        'PENSION',
        'MERCHANT_BANK',
        'OTHER_ORGANIZATION',
        'OTHER_CORPORATE',
        'OTHER'
    ]::text[] AS types
),
active_kr_stocks AS (
    SELECT
        s.id AS stock_id,
        s.market_code,
        s.listing_date
    FROM stock s
    WHERE s.status = 'ACTIVE'
      AND s.market_code IN ('KOSPI', 'KOSDAQ')
      AND s.market_type IN ('KOSPI', 'KOSDAQ')
      AND s.group_code IN ('ST', 'EF', 'EN')
      AND s.ticker BETWEEN '000000' AND '999999'
),
stock_sessions AS (
    SELECT
        s.stock_id,
        s.market_code,
        oc.trade_date,
        ((oc.trade_date - p.start_date) / 100) AS win_100d_idx,
        ((ROW_NUMBER() OVER (PARTITION BY s.stock_id ORDER BY oc.trade_date) - 1) / 30) AS win_30s_idx
    FROM active_kr_stocks s
    JOIN open_calendar oc
      ON oc.market_code = s.market_code
    CROSS JOIN params p
    WHERE s.listing_date IS NULL OR oc.trade_date >= s.listing_date
),
investor_agg AS (
    SELECT
        itd.stock_id,
        itd.trade_date,
        COUNT(*) FILTER (
            WHERE itd.data_status IN ('PROVISIONAL', 'FINAL')
              AND itd.net_quantity IS NOT NULL
              AND itd.net_amount IS NOT NULL
        )::integer AS present_cnt
    FROM stock_investor_trade_daily itd
    CROSS JOIN expected_investor_types eit
    CROSS JOIN params p
    WHERE itd.quote_scope = 'KRX'
      AND itd.trade_date BETWEEN p.start_date AND p.end_date
      AND itd.investor_type = ANY(eit.types)
    GROUP BY itd.stock_id, itd.trade_date
),
missing_windows AS (
    SELECT
        'FHKST03010100:RAW'::text AS source_tr_id,
        '100 calendar days'::text AS window_spec,
        ss.stock_id AS entity_id,
        ss.win_100d_idx AS window_idx,
        1::bigint AS missing_keys
    FROM stock_sessions ss
    LEFT JOIN stock_price_daily spd
      ON spd.stock_id = ss.stock_id
     AND spd.trade_date = ss.trade_date
     AND spd.quote_scope = 'KRX'
    WHERE spd.stock_id IS NULL OR spd.data_status NOT IN ('PROVISIONAL', 'FINAL')

    UNION ALL

    SELECT
        'FHKST03010100:ADJUSTED'::text AS source_tr_id,
        '100 calendar days'::text AS window_spec,
        ss.stock_id AS entity_id,
        ss.win_100d_idx AS window_idx,
        1::bigint AS missing_keys
    FROM stock_sessions ss
    LEFT JOIN stock_price_adjustment spa
      ON spa.stock_id = ss.stock_id
     AND spa.trade_date = ss.trade_date
     AND spa.quote_scope = 'KRX'
    WHERE spa.stock_id IS NULL
       OR spa.adjustment_basis <> 'PROVIDER_ADJUSTED'
       OR spa.adjusted_close IS NULL

    UNION ALL

    SELECT
        'FHPTJ04160001'::text AS source_tr_id,
        '30 open sessions'::text AS window_spec,
        ss.stock_id AS entity_id,
        ss.win_30s_idx AS window_idx,
        (13 - COALESCE(ia.present_cnt, 0))::bigint AS missing_keys
    FROM stock_sessions ss
    LEFT JOIN investor_agg ia
      ON ia.stock_id = ss.stock_id
     AND ia.trade_date = ss.trade_date
    WHERE COALESCE(ia.present_cnt, 0) < 13

    UNION ALL

    SELECT
        CASE
            WHEN s.provider_namespace IN ('kis.idxcode.KOSPI', 'kis.idxcode.KOSDAQ') THEN 'FHKUP03500100'
            ELSE 'FHKST03030100'
        END AS source_tr_id,
        '50 calendar days'::text AS window_spec,
        s.id AS entity_id,
        ((oc.trade_date - p.start_date) / 50) AS window_idx,
        1::bigint AS missing_keys
    FROM index_series s
    JOIN market_index mi ON mi.id = s.index_id
    JOIN open_calendar oc ON oc.market_code = s.calendar_market_code
    CROSS JOIN params p
    LEFT JOIN index_daily idy
      ON idy.series_id = s.id
     AND idy.trade_date = oc.trade_date
    WHERE s.provider = 'KIS'
      AND s.is_active = true
      AND s.is_canonical = true
      AND s.return_basis = 'PRICE'
      AND s.dividend_basis = 'NONE'
      AND (
          (
              s.currency = 'KRW'
              AND s.calendar_market_code IN ('KOSPI', 'KOSDAQ')
              AND s.provider_namespace = 'kis.idxcode.' || s.calendar_market_code
              AND mi.kind IN ('MARKET', 'SECTOR')
          )
          OR (
              s.currency = 'USD'
              AND s.provider_namespace = 'kis.ovrs.idxcode.N'
              AND mi.kind = 'MARKET'
              AND (
                  (s.provider_series_code = 'SPX' AND s.calendar_market_code = 'NYSE')
                  OR (s.provider_series_code = 'NDX' AND s.calendar_market_code = 'NASDAQ')
                  OR (s.provider_series_code = '.DJI' AND s.calendar_market_code = 'NYSE')
              )
          )
      )
      AND (idy.series_id IS NULL OR idy.price_status NOT IN ('PROVISIONAL', 'FINAL'))
),
per_entity_tr AS (
    SELECT
        source_tr_id,
        window_spec,
        entity_id,
        COUNT(DISTINCT window_idx) AS est_calls,
        SUM(missing_keys) AS missing_keys
    FROM missing_windows
    GROUP BY source_tr_id, window_spec, entity_id
),
tr_catalog AS (
    SELECT * FROM (VALUES
        ('FHKST03010100:RAW'::text,      '100 calendar days'::text),
        ('FHKST03010100:ADJUSTED'::text, '100 calendar days'::text),
        ('FHPTJ04160001'::text,          '30 open sessions'::text),
        ('FHKUP03500100'::text,          '50 calendar days'::text),
        ('FHKST03030100'::text,          '50 calendar days'::text)
    ) AS t(source_tr_id, window_spec)
),
tr_summary AS (
    SELECT
        tc.source_tr_id,
        tc.window_spec,
        COUNT(DISTINCT pet.entity_id) AS entities_with_missing,
        COALESCE(SUM(pet.missing_keys), 0)::bigint AS total_missing_keys,
        COALESCE(SUM(pet.est_calls), 0)::bigint AS est_remaining_kis_calls,
        ROUND(COALESCE(SUM(pet.est_calls), 0) * 0.1, 1) AS min_seconds_at_10rps
    FROM tr_catalog tc
    LEFT JOIN per_entity_tr pet
      ON pet.source_tr_id = tc.source_tr_id
    GROUP BY tc.source_tr_id, tc.window_spec
)
SELECT
    source_tr_id,
    window_spec,
    entities_with_missing,
    total_missing_keys,
    est_remaining_kis_calls,
    min_seconds_at_10rps
FROM tr_summary
UNION ALL
SELECT
    'TOTAL'::text AS source_tr_id,
    'ALL'::text AS window_spec,
    NULL::bigint AS entities_with_missing,
    SUM(total_missing_keys)::bigint AS total_missing_keys,
    SUM(est_remaining_kis_calls)::bigint AS est_remaining_kis_calls,
    ROUND(SUM(est_remaining_kis_calls) * 0.1, 1) AS min_seconds_at_10rps
FROM tr_summary;

-- ============================================================================
-- 4. Non-PRESENT Manifest Detail (MISSING / OUT_OF_RANGE / UNSUPPORTED)
-- ============================================================================
WITH params AS (
    SELECT
        :'start_date'::date AS start_date,
        :'end_date'::date   AS end_date
),
open_calendar AS (
    SELECT
        tc.market_code,
        tc.trade_date
    FROM trading_calendar tc
    CROSS JOIN params p
    WHERE tc.trade_date BETWEEN p.start_date AND p.end_date
      AND tc.is_trading_day = true
),
expected_investor_types AS (
    SELECT ARRAY[
        'FOREIGN',
        'INSTITUTION_TOTAL',
        'INDIVIDUAL',
        'FINANCIAL_INVESTMENT',
        'INSURANCE',
        'TRUST',
        'PRIVATE_FUND',
        'BANK',
        'PENSION',
        'MERCHANT_BANK',
        'OTHER_ORGANIZATION',
        'OTHER_CORPORATE',
        'OTHER'
    ]::text[] AS types
),
active_kr_stocks AS (
    SELECT
        s.id AS stock_id,
        s.market_code,
        s.ticker,
        s.name,
        s.listing_date
    FROM stock s
    WHERE s.status = 'ACTIVE'
      AND s.market_code IN ('KOSPI', 'KOSDAQ')
      AND s.market_type IN ('KOSPI', 'KOSDAQ')
      AND s.group_code IN ('ST', 'EF', 'EN')
      AND s.ticker BETWEEN '000000' AND '999999'
),
stock_sessions AS (
    SELECT
        s.stock_id,
        s.market_code,
        s.ticker,
        s.name,
        s.listing_date,
        oc.trade_date,
        p.end_date,
        (s.listing_date IS NULL OR oc.trade_date >= s.listing_date) AS is_listed
    FROM active_kr_stocks s
    JOIN open_calendar oc
      ON oc.market_code = s.market_code
    CROSS JOIN params p
),
investor_agg AS (
    SELECT
        itd.stock_id,
        itd.trade_date,
        COUNT(*) FILTER (
            WHERE itd.data_status IN ('PROVISIONAL', 'FINAL')
              AND itd.net_quantity IS NOT NULL
              AND itd.net_amount IS NOT NULL
        )::integer AS present_cnt,
        COUNT(*) FILTER (
            WHERE itd.data_status = 'INCOMPLETE'
               OR itd.net_quantity IS NULL
               OR itd.net_amount IS NULL
        )::integer AS incomplete_cnt,
        ARRAY_AGG(itd.investor_type) FILTER (
            WHERE itd.data_status IN ('PROVISIONAL', 'FINAL')
              AND itd.net_quantity IS NOT NULL
              AND itd.net_amount IS NOT NULL
        ) AS present_types
    FROM stock_investor_trade_daily itd
    CROSS JOIN expected_investor_types eit
    CROSS JOIN params p
    WHERE itd.quote_scope = 'KRX'
      AND itd.trade_date BETWEEN p.start_date AND p.end_date
      AND itd.investor_type = ANY(eit.types)
    GROUP BY itd.stock_id, itd.trade_date
),
kr_supported_series AS (
    SELECT
        'KR'::text AS market_group,
        s.calendar_market_code AS market_code,
        'FHKUP03500100'::text AS source_tr_id,
        s.id AS series_id,
        mi.index_key AS entity_code,
        mi.name AS entity_name,
        true AS is_supported,
        NULL::text AS unsupported_reason
    FROM index_series s
    JOIN market_index mi ON mi.id = s.index_id
    WHERE s.provider = 'KIS'
      AND s.is_active = true
      AND s.is_canonical = true
      AND s.return_basis = 'PRICE'
      AND s.dividend_basis = 'NONE'
      AND s.currency = 'KRW'
      AND s.calendar_market_code IN ('KOSPI', 'KOSDAQ')
      AND s.provider_namespace = 'kis.idxcode.' || s.calendar_market_code
      AND mi.kind IN ('MARKET', 'SECTOR')
),
us_supported_series AS (
    SELECT
        'US'::text AS market_group,
        s.calendar_market_code AS market_code,
        'FHKST03030100'::text AS source_tr_id,
        s.id AS series_id,
        s.provider_series_code AS entity_code,
        mi.name AS entity_name,
        true AS is_supported,
        NULL::text AS unsupported_reason
    FROM index_series s
    JOIN market_index mi ON mi.id = s.index_id
    WHERE s.provider = 'KIS'
      AND s.is_active = true
      AND s.is_canonical = true
      AND s.return_basis = 'PRICE'
      AND s.dividend_basis = 'NONE'
      AND s.currency = 'USD'
      AND s.provider_namespace = 'kis.ovrs.idxcode.N'
      AND mi.kind = 'MARKET'
      AND (
          (s.provider_series_code = 'SPX' AND s.calendar_market_code = 'NYSE')
          OR (s.provider_series_code = 'NDX' AND s.calendar_market_code = 'NASDAQ')
          OR (s.provider_series_code = '.DJI' AND s.calendar_market_code = 'NYSE')
      )
),
us_unsupported_catalog AS (
    SELECT * FROM (VALUES
        ('COMP'::text, 'NASDAQ Composite'::text, 'NASDAQ'::text, -1001::bigint),
        ('SOX'::text,  'PHLX Semiconductor'::text, 'NASDAQ'::text, -1002::bigint)
    ) AS v(series_code, series_name, default_market_code, fallback_entity_id)
),
us_unsupported_series AS (
    SELECT
        'US'::text AS market_group,
        COALESCE(s.calendar_market_code, cat.default_market_code) AS market_code,
        'FHKST03030100'::text AS source_tr_id,
        COALESCE(s.id, cat.fallback_entity_id) AS series_id,
        cat.series_code AS entity_code,
        COALESCE(mi.name, cat.series_name) AS entity_name,
        false AS is_supported,
        'KIS_US_INDEX_UNSUPPORTED_SERIES'::text AS unsupported_reason
    FROM us_unsupported_catalog cat
    LEFT JOIN index_series s
      ON s.provider = 'KIS'
     AND s.provider_namespace = 'kis.ovrs.idxcode.N'
     AND s.provider_series_code = cat.series_code
     AND s.is_active = true
     AND s.is_canonical = true
    LEFT JOIN market_index mi
      ON mi.id = s.index_id
    UNION ALL
    SELECT
        'US'::text AS market_group,
        s.calendar_market_code AS market_code,
        'FHKST03030100'::text AS source_tr_id,
        s.id AS series_id,
        s.provider_series_code AS entity_code,
        mi.name AS entity_name,
        false AS is_supported,
        'KIS_US_INDEX_UNSUPPORTED_SERIES'::text AS unsupported_reason
    FROM index_series s
    JOIN market_index mi ON mi.id = s.index_id
    LEFT JOIN us_supported_series uss ON uss.series_id = s.id
    WHERE s.provider = 'KIS'
      AND s.provider_namespace = 'kis.ovrs.idxcode.N'
      AND s.is_active = true
      AND s.is_canonical = true
      AND s.provider_series_code NOT IN ('COMP', 'SOX')
      AND uss.series_id IS NULL
),
all_index_series AS (
    SELECT * FROM kr_supported_series
    UNION ALL
    SELECT * FROM us_supported_series
    UNION ALL
    SELECT * FROM us_unsupported_series
),
manifest_detail AS (
    -- 1) stock_price_daily
    SELECT
        'KR'::text AS market_group,
        ss.market_code,
        'stock_price_daily'::text AS dataset,
        'FHKST03010100:RAW'::text AS source_tr_id,
        'STOCK'::text AS entity_type,
        ss.stock_id AS entity_id,
        ss.ticker AS entity_code,
        ss.name AS entity_name,
        ss.listing_date,
        ss.trade_date,
        CASE
            WHEN NOT ss.is_listed THEN 'OUT_OF_RANGE'
            ELSE 'MISSING'
        END AS status,
        CASE
            WHEN NOT ss.is_listed AND ss.listing_date > ss.end_date THEN 'LISTED_AFTER_END_DATE'
            WHEN NOT ss.is_listed THEN 'BEFORE_LISTING_DATE'
            WHEN spd.stock_id IS NULL THEN 'NO_ROW'
            ELSE 'INCOMPLETE_ROW'
        END AS reason,
        1::integer AS expected_keys,
        0::integer AS present_keys,
        CASE WHEN ss.is_listed THEN 1 ELSE 0 END AS missing_keys,
        CASE
            WHEN NOT ss.is_listed THEN 'listing_date=' || ss.listing_date::text
            WHEN spd.stock_id IS NULL THEN 'quote_scope=KRX row absent'
            ELSE 'data_status=' || spd.data_status
        END AS detail
    FROM stock_sessions ss
    LEFT JOIN stock_price_daily spd
      ON spd.stock_id = ss.stock_id
     AND spd.trade_date = ss.trade_date
     AND spd.quote_scope = 'KRX'
    WHERE NOT ss.is_listed
       OR spd.stock_id IS NULL
       OR spd.data_status NOT IN ('PROVISIONAL', 'FINAL')

    UNION ALL

    -- 2) stock_price_adjustment
    SELECT
        'KR'::text AS market_group,
        ss.market_code,
        'stock_price_adjustment'::text AS dataset,
        'FHKST03010100:ADJUSTED'::text AS source_tr_id,
        'STOCK'::text AS entity_type,
        ss.stock_id AS entity_id,
        ss.ticker AS entity_code,
        ss.name AS entity_name,
        ss.listing_date,
        ss.trade_date,
        CASE
            WHEN NOT ss.is_listed THEN 'OUT_OF_RANGE'
            ELSE 'MISSING'
        END AS status,
        CASE
            WHEN NOT ss.is_listed AND ss.listing_date > ss.end_date THEN 'LISTED_AFTER_END_DATE'
            WHEN NOT ss.is_listed THEN 'BEFORE_LISTING_DATE'
            WHEN spa.stock_id IS NULL THEN 'NO_ROW'
            ELSE 'INVALID_OR_NULL_ADJUSTED_CLOSE'
        END AS reason,
        1::integer AS expected_keys,
        0::integer AS present_keys,
        CASE WHEN ss.is_listed THEN 1 ELSE 0 END AS missing_keys,
        CASE
            WHEN NOT ss.is_listed THEN 'listing_date=' || ss.listing_date::text
            WHEN spa.stock_id IS NULL THEN 'quote_scope=KRX adjustment row absent'
            ELSE 'adjustment_basis=' || spa.adjustment_basis
        END AS detail
    FROM stock_sessions ss
    LEFT JOIN stock_price_adjustment spa
      ON spa.stock_id = ss.stock_id
     AND spa.trade_date = ss.trade_date
     AND spa.quote_scope = 'KRX'
    WHERE NOT ss.is_listed
       OR spa.stock_id IS NULL
       OR spa.adjustment_basis <> 'PROVIDER_ADJUSTED'
       OR spa.adjusted_close IS NULL

    UNION ALL

    -- 3) stock_investor_trade_daily (13 investor types)
    SELECT
        'KR'::text AS market_group,
        ss.market_code,
        'stock_investor_trade_daily'::text AS dataset,
        'FHPTJ04160001'::text AS source_tr_id,
        'STOCK'::text AS entity_type,
        ss.stock_id AS entity_id,
        ss.ticker AS entity_code,
        ss.name AS entity_name,
        ss.listing_date,
        ss.trade_date,
        CASE
            WHEN NOT ss.is_listed THEN 'OUT_OF_RANGE'
            ELSE 'MISSING'
        END AS status,
        CASE
            WHEN NOT ss.is_listed AND ss.listing_date > ss.end_date THEN 'LISTED_AFTER_END_DATE'
            WHEN NOT ss.is_listed THEN 'BEFORE_LISTING_DATE'
            WHEN COALESCE(ia.present_cnt, 0) = 0 AND COALESCE(ia.incomplete_cnt, 0) = 0 THEN 'NO_ROW'
            WHEN COALESCE(ia.present_cnt, 0) = 0 THEN 'INCOMPLETE_ALL_13'
            ELSE 'PARTIAL_OR_INCOMPLETE'
        END AS reason,
        13::integer AS expected_keys,
        CASE WHEN ss.is_listed THEN COALESCE(ia.present_cnt, 0) ELSE 0 END AS present_keys,
        CASE WHEN ss.is_listed THEN 13 - COALESCE(ia.present_cnt, 0) ELSE 0 END AS missing_keys,
        CASE
            WHEN NOT ss.is_listed THEN 'listing_date=' || ss.listing_date::text
            WHEN COALESCE(ia.present_cnt, 0) = 0 AND COALESCE(ia.incomplete_cnt, 0) = 0 THEN 'all 13 investor types absent'
            ELSE 'missing_types=' || ARRAY_TO_STRING(
                ARRAY(
                    SELECT t
                    FROM unnest(eit.types) AS t
                    WHERE NOT (t = ANY(COALESCE(ia.present_types, ARRAY[]::text[])))
                ),
                ','
            )
        END AS detail
    FROM stock_sessions ss
    CROSS JOIN expected_investor_types eit
    LEFT JOIN investor_agg ia
      ON ia.stock_id = ss.stock_id
     AND ia.trade_date = ss.trade_date
    WHERE NOT ss.is_listed
       OR COALESCE(ia.present_cnt, 0) < 13

    UNION ALL

    -- 4) index_daily (KR supported + US supported + US COMP/SOX unsupported)
    SELECT
        ais.market_group,
        ais.market_code,
        'index_daily'::text AS dataset,
        ais.source_tr_id,
        'INDEX_SERIES'::text AS entity_type,
        ais.series_id AS entity_id,
        ais.entity_code,
        ais.entity_name,
        NULL::date AS listing_date,
        oc.trade_date,
        CASE
            WHEN NOT ais.is_supported THEN 'UNSUPPORTED'
            ELSE 'MISSING'
        END AS status,
        CASE
            WHEN NOT ais.is_supported THEN ais.unsupported_reason
            WHEN idy.series_id IS NULL THEN 'NO_ROW'
            ELSE 'INCOMPLETE_ROW'
        END AS reason,
        1::integer AS expected_keys,
        0::integer AS present_keys,
        CASE WHEN ais.is_supported THEN 1 ELSE 0 END AS missing_keys,
        CASE
            WHEN NOT ais.is_supported THEN 'KIS US endpoint supports only SPX, NDX, .DJI'
            WHEN idy.series_id IS NULL THEN 'index_daily row absent'
            ELSE 'price_status=' || idy.price_status
        END AS detail
    FROM all_index_series ais
    JOIN open_calendar oc
      ON oc.market_code = ais.market_code
    LEFT JOIN index_daily idy
      ON ais.is_supported
     AND idy.series_id = ais.series_id
     AND idy.trade_date = oc.trade_date
    WHERE NOT ais.is_supported
       OR idy.series_id IS NULL
       OR idy.price_status NOT IN ('PROVISIONAL', 'FINAL')
)
SELECT
    market_group,
    market_code,
    dataset,
    source_tr_id,
    entity_type,
    entity_id,
    entity_code,
    entity_name,
    listing_date,
    trade_date,
    status,
    reason,
    expected_keys,
    present_keys,
    missing_keys,
    detail
FROM manifest_detail
ORDER BY
    market_group,
    dataset,
    market_code,
    entity_code,
    trade_date;
