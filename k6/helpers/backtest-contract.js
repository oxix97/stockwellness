// Independent oracle: BacktestEngineTest dca_one_year_exact_xirr_and_same_month_single_deposit.
const dates = ['2025-01-02', '2025-01-15', '2026-01-02'];
const benchmarkRates = [0, 5, 10];
export const VALID_BACKTEST_BENCHMARKS = Object.freeze(['KOSPI', 'KOSDAQ', 'SP500']);
const DAYS_IN_MONTH = [31, 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31];

function isObject(value) {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function isFiniteNumber(value) {
  return typeof value === 'number' && Number.isFinite(value);
}

function isIsoDate(value) {
  if (typeof value !== 'string' || value.length !== 10) return false;
  const match = /^(\d{4})-(\d{2})-(\d{2})$/.exec(value);
  if (!match) return false;
  const year = Number(match[1]);
  const month = Number(match[2]);
  const day = Number(match[3]);
  if (month < 1 || month > 12) return false;
  const isLeap = year % 4 === 0 && (year % 100 !== 0 || year % 400 === 0);
  const maxDay = month === 2 && isLeap ? 29 : DAYS_IN_MONTH[month - 1];
  return day >= 1 && day <= maxDay;
}

export function backtestFixtureFailure(res, strategy) {
  if (!res || res.status !== 200) return 'HTTP status';
  let body;
  try { body = JSON.parse(res.body); } catch (_) { return 'invalid JSON'; }
  const data = body && body.data;
  if (!data || body.success === false || !['LUMP_SUM', 'DCA'].includes(strategy)) return 'missing data or strategy';
  const dca = strategy === 'DCA';
  if (data.primaryBenchmark !== 'KOSPI' || data.calculationMethod !== (dca ? 'DCA_XIRR_TWR' : 'LUMP_SUM_CAGR_TWR')) return 'benchmark or strategy';
  const equal = (value, expected) => typeof value === 'number' && Number.isFinite(value) && Math.abs(value - expected) <= 0.0001;
  if (!Array.isArray(data.dailyResults) || data.dailyResults.length !== 3) return 'daily results';
  for (let i = 0; i < dates.length; i++) {
    const day = data.dailyResults[i];
    const value = i === 0 ? 1000 : (i === 2 && dca ? 2100 : 1100);
    const invested = i === 2 && dca ? 2000 : 1000;
    if (!day || day.date !== dates[i] || !equal(day.totalValue, value) || !equal(day.totalInvested, invested)
        || !equal(day.totalValue - day.totalInvested, value - invested) || !equal(day.returnRate, i === 1 ? 10 : 0)
        || !equal(day.benchmarkReturnRate, benchmarkRates[i]) || !day.benchmarkReturnRates
        || !equal(day.benchmarkReturnRates.KOSPI, benchmarkRates[i])) return `daily result ${i}`;
  }
  if (!equal(data.totalReturnRate, 10) || !equal(data.timeWeightedReturnRate, 10)
      || (dca ? data.cagr !== null || !equal(data.xirr, 10) : !equal(data.cagr, 10) || data.xirr !== null)) return 'return metrics';
  return null;
}

export function backtestStructuralFailure(res, strategy, expectedBenchmark) {
  if (!res || res.status !== 200) return 'HTTP status';
  let body;
  try { body = JSON.parse(res.body); } catch (_) { return 'invalid JSON'; }
  if (!isObject(body) || body.success === false || !isObject(body.data)) return 'missing data';
  if (!['LUMP_SUM', 'DCA'].includes(strategy)) return 'invalid strategy';
  if (typeof expectedBenchmark !== 'string' || !VALID_BACKTEST_BENCHMARKS.includes(expectedBenchmark)) {
    return 'invalid benchmark';
  }
  const data = body.data;
  const dca = strategy === 'DCA';
  if (data.primaryBenchmark !== expectedBenchmark) return 'primaryBenchmark mismatch';
  if (data.calculationMethod !== (dca ? 'DCA_XIRR_TWR' : 'LUMP_SUM_CAGR_TWR')) return 'calculationMethod mismatch';
  if (!Array.isArray(data.dailyResults) || data.dailyResults.length === 0) return 'dailyResults empty';

  let prevDate = '';
  for (let i = 0; i < data.dailyResults.length; i++) {
    const day = data.dailyResults[i];
    if (!isObject(day) || !isIsoDate(day.date)) return `daily result ${i} date`;
    if (i > 0 && prevDate >= day.date) return `daily result ${i} date order`;
    prevDate = day.date;
    if (!isFiniteNumber(day.totalValue) || day.totalValue < 0) return `daily result ${i} totalValue`;
    if (!isFiniteNumber(day.totalInvested) || day.totalInvested <= 0) return `daily result ${i} totalInvested`;
    if (!isFiniteNumber(day.returnRate)) return `daily result ${i} returnRate`;
    if (!isFiniteNumber(day.benchmarkReturnRate)) return `daily result ${i} benchmarkReturnRate`;
    if (!isObject(day.benchmarkReturnRates)
        || !Object.prototype.hasOwnProperty.call(day.benchmarkReturnRates, expectedBenchmark)
        || !isFiniteNumber(day.benchmarkReturnRates[expectedBenchmark])) {
      return `daily result ${i} benchmarkReturnRates`;
    }
  }

  if (!isFiniteNumber(data.totalReturnRate) || !isFiniteNumber(data.timeWeightedReturnRate)) return 'return metrics';
  if (dca ? (data.cagr !== null || !isFiniteNumber(data.xirr)) : (!isFiniteNumber(data.cagr) || data.xirr !== null)) {
    return 'annualized metrics';
  }
  return null;
}
