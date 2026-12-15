import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter } from 'k6/metrics';
import { requireEnv, optionalEnv } from '../helpers/env.js';
import { authHeaders } from '../helpers/headers.js';
import { quickOptions, readOptions, heavyReadOptions } from '../helpers/options.js';
import {
  VALID_BACKTEST_BENCHMARKS,
  backtestFixtureFailure,
  backtestStructuralFailure,
} from '../helpers/backtest-contract.js';

const BASE_URL = requireEnv('BASE_URL');
const PORTFOLIO_ID = requireEnv('PORTFOLIO_ID');
const STRATEGY = optionalEnv('BACKTEST_STRATEGY', 'LUMP_SUM');
const MODE = optionalEnv('BACKTEST_CONTRACT_MODE', 'baseline');
if (!['LUMP_SUM', 'DCA'].includes(STRATEGY)) throw new Error('BACKTEST_STRATEGY must be LUMP_SUM or DCA');
if (!['baseline', 'structural', 'fixture'].includes(MODE)) {
  throw new Error('BACKTEST_CONTRACT_MODE must be baseline, structural, or fixture');
}
const fixture = MODE === 'fixture';
const structural = MODE === 'structural';
const strict = fixture || structural;
const amount = Number(optionalEnv('BACKTEST_AMOUNT', fixture ? '1000' : '10000000'));
const period = optionalEnv('BACKTEST_PERIOD', fixture ? 'ALL' : '1Y');
const benchmark = optionalEnv('BENCHMARK_TICKER', strict ? 'KOSPI' : 'SPY');
const rebalancingPeriod = structural ? optionalEnv('BACKTEST_REBALANCING', 'NONE') : (fixture ? 'NONE' : 'MONTHLY');
const dividendReinvestedRaw = optionalEnv('BACKTEST_DIVIDEND_REINVESTED', 'false');
if (fixture && (PORTFOLIO_ID !== '9003' || amount !== 1000 || period !== 'ALL' || benchmark !== 'KOSPI')) {
  throw new Error('Fixture requires portfolio 9003, amount 1000, ALL period and KOSPI');
}
if (structural) {
  if (!Number.isFinite(amount) || amount <= 0) {
    throw new Error('BACKTEST_AMOUNT must be a positive finite number');
  }
  if (!VALID_BACKTEST_BENCHMARKS.includes(benchmark)) {
    throw new Error(`BENCHMARK_TICKER must be one of ${VALID_BACKTEST_BENCHMARKS.join(', ')}`);
  }
  if (!['true', 'false'].includes(dividendReinvestedRaw)) {
    throw new Error('BACKTEST_DIVIDEND_REINVESTED must be true or false');
  }
}
const dividendReinvested = structural ? dividendReinvestedRaw === 'true' : !fixture;
const contractFailures = new Counter('backtest_contract_failures');
const base = (__ENV.K6_MODE === 'quick' ? quickOptions : strict ? heavyReadOptions : readOptions)('backtest_heavy');
export const options = strict ? {
  ...base,
  thresholds: { ...base.thresholds, http_req_failed: ['rate==0'], checks: ['rate==1'], backtest_contract_failures: ['count==0'] },
} : base;

export default function () {
  const payload = {
    strategy: STRATEGY,
    amount,
    period,
    dividendReinvested,
    rebalancingPeriod,
  };
  if (strict) payload.primaryBenchmark = benchmark;
  else payload.benchmarkTicker = benchmark;
  const res = http.post(`${BASE_URL}/api/v1/portfolios/${PORTFOLIO_ID}/analysis/backtest`, JSON.stringify(payload), {
    headers: authHeaders(), tags: { api: 'analysis_backtest', type: 'heavy', strategy: STRATEGY }, timeout: '15s',
  });
  if (fixture) {
    const failure = backtestFixtureFailure(res, STRATEGY);
    contractFailures.add(failure ? 1 : 0);
    check(res, { 'backtest fixture contract': () => failure === null });
    if (failure) console.error(`backtest ${STRATEGY} contract failed: ${failure}`);
  } else if (structural) {
    const failure = backtestStructuralFailure(res, STRATEGY, benchmark);
    contractFailures.add(failure ? 1 : 0);
    check(res, { 'backtest structural contract': () => failure === null });
    if (failure) console.error(`backtest ${STRATEGY} structural contract failed: ${failure}`);
  } else {
    check(res, {
      'backtest status is 200': (r) => r.status === 200,
      'backtest has result': (r) => {
        try { return Boolean(r.json()?.data); } catch (_) { return false; }
      },
    });
  }
  sleep(1);
}
