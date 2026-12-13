import { test } from 'node:test';
import assert from 'node:assert/strict';
import { backtestFixtureFailure, backtestStructuralFailure } from '../helpers/backtest-contract.js';

const dailyResults = [
  { date: '2025-01-02', totalValue: 1000, totalInvested: 1000, returnRate: 0, benchmarkReturnRate: 0, benchmarkReturnRates: { KOSPI: 0 } },
  { date: '2025-01-15', totalValue: 1100, totalInvested: 1000, returnRate: 10, benchmarkReturnRate: 5, benchmarkReturnRates: { KOSPI: 5 } },
  { date: '2026-01-02', totalValue: 1100, totalInvested: 1000, returnRate: 0, benchmarkReturnRate: 10, benchmarkReturnRates: { KOSPI: 10 } },
];
const lump = { primaryBenchmark: 'KOSPI', calculationMethod: 'LUMP_SUM_CAGR_TWR', dailyResults, totalReturnRate: 10, timeWeightedReturnRate: 10, cagr: 10, xirr: null };
const dca = { ...lump, calculationMethod: 'DCA_XIRR_TWR', cagr: null, xirr: 10, totalReturnRate: 10,
  dailyResults: [...dailyResults.slice(0, 2), { ...dailyResults[2], totalValue: 2100, totalInvested: 2000 }] };
const response = (data, status = 200) => ({ status, body: JSON.stringify({ data }) });

test('accepts independently calculated lump sum and DCA results', () => {
  assert.equal(backtestFixtureFailure(response(lump), 'LUMP_SUM'), null);
  assert.equal(backtestFixtureFailure(response(dca), 'DCA'), null);
});
test('rejects one error, empty or corrupted response for either strategy', () => {
  for (const [strategy, data] of [['LUMP_SUM', lump], ['DCA', dca]]) {
    for (const res of [response(data, 500), response(null), { status: 200, body: '{' },
      response({ ...data, primaryBenchmark: 'SP500' }), response({ ...data, cagr: 99 }),
      response({ ...data, xirr: 99 }), response({ ...data, dailyResults: [] }),
      response({ ...data, dailyResults: data.dailyResults.map((d, i) => i === 2 ? { ...d, totalValue: d.totalValue + 1 } : d) }),
      response({ ...data, dailyResults: data.dailyResults.map((d, i) => i === 2 ? { ...d, date: '2026-01-03' } : d) }),
      response({ ...data, dailyResults: data.dailyResults.map((d, i) => i === 2 ? { ...d, benchmarkReturnRate: 9 } : d) }),
      response({ ...data, dailyResults: data.dailyResults.map((d, i) => i === 0 ? { ...d, returnRate: null } : d) }),
      response({ ...data, dailyResults: data.dailyResults.map((d, i) => i === 1 ? { ...d, returnRate: undefined } : d) }),
      response({ ...data, dailyResults: data.dailyResults.map((d, i) => i === 2 ? { ...d, returnRate: 1 } : d) }),
      response({ ...data, dailyResults: data.dailyResults.map((d, i) => i === 1 ? { ...d, benchmarkReturnRates: undefined } : d) }),
      response({ ...data, dailyResults: data.dailyResults.map((d, i) => i === 1 ? { ...d, benchmarkReturnRates: null } : d) }),
      response({ ...data, dailyResults: data.dailyResults.map((d, i) => i === 1 ? { ...d, benchmarkReturnRates: {} } : d) }),
      response({ ...data, dailyResults: data.dailyResults.map((d, i) => i === 1 ? { ...d, benchmarkReturnRates: { KOSPI: null } } : d) }),
      response({ ...data, dailyResults: data.dailyResults.map((d, i) => i === 1 ? { ...d, benchmarkReturnRates: { KOSPI: 6 } } : d) }),
      response({ ...data, totalReturnRate: 6 })]) {
      assert.notEqual(backtestFixtureFailure(res, strategy), null);
    }
  }
});

function buildStructuralPayload(strategy, benchmark) {
  const dca = strategy === 'DCA';
  return {
    primaryBenchmark: benchmark,
    calculationMethod: dca ? 'DCA_XIRR_TWR' : 'LUMP_SUM_CAGR_TWR',
    dailyResults: [
      {
        date: '2024-02-29',
        totalValue: 0,
        totalInvested: 10000000,
        returnRate: -100,
        benchmarkReturnRate: -1.5,
        benchmarkReturnRates: { [benchmark]: -1.5, KOSPI: 0 },
      },
      {
        date: '2025-03-01',
        totalValue: 12500000,
        totalInvested: dca ? 20000000 : 10000000,
        returnRate: dca ? -37.5 : 25,
        benchmarkReturnRate: 4.2,
        benchmarkReturnRates: { [benchmark]: 4.2 },
      },
    ],
    totalReturnRate: dca ? -37.5 : 25,
    timeWeightedReturnRate: 12.34,
    cagr: dca ? null : 24.5,
    xirr: dca ? -18.2 : null,
  };
}

test('structural accepts valid LUMP_SUM and DCA payloads across KOSPI, KOSDAQ, SP500', () => {
  for (const benchmark of ['KOSPI', 'KOSDAQ', 'SP500']) {
    for (const strategy of ['LUMP_SUM', 'DCA']) {
      const payload = buildStructuralPayload(strategy, benchmark);
      assert.equal(backtestStructuralFailure({ status: 200, body: JSON.stringify({ success: true, data: payload }) }, strategy, benchmark), null);
      assert.equal(backtestStructuralFailure(response(payload), strategy, benchmark), null);
    }
  }
});

test('structural rejects envelope, benchmark, dailyResults, date order, and cagr/xirr cross errors', () => {
  for (const strategy of ['LUMP_SUM', 'DCA']) {
    const benchmark = 'KOSDAQ';
    const data = buildStructuralPayload(strategy, benchmark);
    const otherBenchmark = 'SP500';
    const cases = [
      response(data, 500),
      { status: 200, body: '{' },
      { status: 200, body: JSON.stringify({ success: false, data }) },
      response(null),
      response({ ...data, primaryBenchmark: otherBenchmark }),
      response({ ...data, calculationMethod: strategy === 'DCA' ? 'LUMP_SUM_CAGR_TWR' : 'DCA_XIRR_TWR' }),
      response({ ...data, dailyResults: [] }),
      response({ ...data, dailyResults: [data.dailyResults[1], data.dailyResults[0]] }),
      response({ ...data, dailyResults: [data.dailyResults[0], { ...data.dailyResults[1], date: data.dailyResults[0].date }] }),
      response({ ...data, dailyResults: [{ ...data.dailyResults[0], date: '2025-02-29' }] }),
      response({ ...data, dailyResults: [{ ...data.dailyResults[0], date: '2025/01/02' }] }),
      response({ ...data, dailyResults: [{ ...data.dailyResults[0], totalValue: -1 }] }),
      response({ ...data, dailyResults: [{ ...data.dailyResults[0], totalInvested: 0 }] }),
      response({ ...data, dailyResults: [{ ...data.dailyResults[0], returnRate: null }] }),
      response({ ...data, dailyResults: [{ ...data.dailyResults[0], benchmarkReturnRate: undefined }] }),
      response({ ...data, dailyResults: [{ ...data.dailyResults[0], benchmarkReturnRates: { KOSPI: 1 } }] }),
      response({ ...data, dailyResults: [{ ...data.dailyResults[0], benchmarkReturnRates: { [benchmark]: null } }] }),
      response({ ...data, totalReturnRate: null }),
      response({ ...data, timeWeightedReturnRate: undefined }),
      response({ ...data, cagr: strategy === 'DCA' ? 5 : null }),
      response({ ...data, xirr: strategy === 'DCA' ? null : 5 }),
    ];
    for (const res of cases) {
      assert.notEqual(backtestStructuralFailure(res, strategy, benchmark), null);
    }
    assert.notEqual(backtestStructuralFailure(response(data), strategy, 'SPY'), null);
    assert.notEqual(backtestStructuralFailure(response(data), 'OTHER', benchmark), null);
  }
});
