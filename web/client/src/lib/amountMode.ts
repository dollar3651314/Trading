/**
 * "按金额"下单的计算和校验（12/01 Amos 批的原型 B：amount-mode/directions/b.html 的脚本移植过来，规则一致）。
 * 客户填本金 M，再用滑杆（×10 / 50 / 100 / 200 / 500 / 1000）或直接填下单金额 N；系统按价格换成手数（按品种步长就近取整，正好超上限时向下取），
 * 显示实际下单金额、手数、倍数、强平价（亏光本金的价格）、手续费、涨（跌）1% 赚多少。
 * 一次只给一条错误（先本金后金额，挑最严的一条，并写"最多 / 最少填 X"）。这里只是显示和提交前的检查：服务端按成交价重算，客户端的倍数不提交。
 * 金额用 number 计算（显示用，保留 2 位）；提交的手数是按步长取整后的字符串。
 */
import type { Side } from '../api/types';
import { fxMaxUsd, type FxCaps } from './fxLimits';

export const SNAPS = [10, 50, 100, 200, 500, 1000] as const;

export interface AmountSymbol {
  contractSize: string;
  minLots: string;
  maxLots: string;
  lotStep: string;
  feeRate: string;
}

export interface AmountMarket {
  /** 买入用 ask、卖出用 bid */
  bid: number;
  ask: number;
  /** 报价币种对 USD 的汇率（USD 报价是 1） */
  usdRate: number;
  /** 可用余额（USDT） */
  available: number;
  /** 外汇限额（12/02，只有外汇品种、后端给了才有）：金额最多填的数按单笔上限和合计还能下的算 */
  fx?: FxCaps | null;
}

export interface AmountState {
  side: Side;
  /** 本金输入框的原文 */
  margin: string;
  /** snap：金额 = 本金 × 档位；typed：客户自己填的金额 */
  mode: 'snap' | 'typed';
  /** 档位（snap 时有效） */
  k: number;
  /** 金额输入框的原文（typed 时有效） */
  value: string;
}

export type AmountError =
  | { field: 'margin'; key: 'positive' }
  | { field: 'margin'; key: 'marginMax'; max: number }
  | { field: 'margin'; key: 'balanceMax'; max: number }
  /** 可用余额连最少的本金和手续费都付不起 */
  | { field: 'value'; key: 'insufficient' }
  | { field: 'value'; key: 'positive' }
  | { field: 'value'; key: 'minSnap'; min: number }
  | { field: 'value'; key: 'notBelowMargin'; min: number }
  | { field: 'value'; key: 'min'; min: number }
  | { field: 'value'; key: 'maxLots'; max: number; lots: string }
  /** 12/02 外汇单笔上限 / 外汇持仓合计还能下的：max 是最多填多少，limit 是上限，room 是合计还能下多少 */
  | { field: 'value'; key: 'fxOrderMax'; max: number; limit: number }
  | { field: 'value'; key: 'fxUserMax'; max: number; limit: number; room: number }
  /** 外汇限额内连最小手数都下不了（单笔上限或合计还能下的太少）：暂时不能按金额下这个品种（PR #89 审查） */
  | { field: 'value'; key: 'fxNoRoom' }
  /** 外汇限额内最多只能下 max（按步长取整后的实际金额），本金比它大就不可能"金额 ≥ 本金"：by 是哪个限额 */
  | { field: 'margin'; key: 'fxMarginMax'; max: number; by: 'order' | 'user' };

export interface AmountQuote {
  price: number;
  /** 按步长取整后的手数（字符串，按步长的小数位） */
  lots: string;
  lotsNum: number;
  /** 实际下单金额 = 手数 × 价格 × 合约 × 汇率（USD） */
  notional: number;
  fee: number;
  /** 不取整的手续费（和后端一样），判断本金 + 手续费 ≤ 可用时用 */
  feeRaw: number;
}

export type AmountResult =
  | { ok: true; margin: number; quote: AmountQuote; leverage: number; liq: number | null; pct: number; profit: number }
  | { ok: false; error: AmountError | null };

export const r2 = (x: number) => Math.round(x * 100) / 100;

export function stepDecimals(step: string): number {
  const s = String(step).replace(/0+$/, '');
  return s.includes('.') ? s.split('.')[1].length : 0;
}

/** 金额框、本金框的输入：只留数字和一个小数点，最多 2 位小数、12 个字符（去掉千分位） */
export function sanitizeAmount(v: string): string {
  let s = v.replace(/[^\d.,]/g, '').replace(/,/g, '');
  const i = s.indexOf('.');
  if (i >= 0) s = s.slice(0, i + 1) + s.slice(i + 1).replace(/\./g, '').slice(0, 2);
  return s.slice(0, 12);
}

/** 解析输入：空 → null；格式不对 → NaN */
export function parseAmount(s: string | null | undefined): number | null {
  const v = String(s ?? '').replace(/,/g, '').trim();
  if (v === '') return null;
  if (!/^\d*\.?\d*$/.test(v) || v === '.') return NaN;
  return Number(v);
}

const price = (side: Side, m: AmountMarket) => (side === 'buy' ? m.ask : m.bid);

/** 最小下单金额（最小手数），按分向上取整 */
export function minNotional(side: Side, s: AmountSymbol, m: AmountMarket): number {
  return Math.ceil(Number(s.minLots) * Number(s.contractSize) * price(side, m) * m.usdRate * 100 - 1e-9) / 100;
}

/** 最大下单金额（最大手数），按分向下取整。单客户持仓上限、外汇限额客户端不知道，由服务端拒单 */
export function maxNotional(side: Side, s: AmountSymbol, m: AmountMarket): number {
  return Math.floor(Number(s.maxLots) * Number(s.contractSize) * price(side, m) * m.usdRate * 100) / 100;
}

/** 按步长取整后的手数 → 报价（实际金额按分四舍五入，手续费按实际金额） */
function quoteOf(side: Side, s: AmountSymbol, m: AmountMarket, q: number): AmountQuote {
  const p = price(side, m);
  const lotsNum = q * Number(s.lotStep);
  const notional = r2(lotsNum * Number(s.contractSize) * p * m.usdRate);
  // 手续费：显示按分（fee）；判断够不够付用不取整的（feeRaw = 手数 × 合约 × 价格 × 汇率 × 费率，和后端 OrderCalc.fee 一样不按分取整，PR #91 审查）
  const feeRaw = lotsNum * Number(s.contractSize) * p * m.usdRate * Number(s.feeRate);
  return { price: p, lots: lotsNum.toFixed(stepDecimals(s.lotStep)), lotsNum, notional, fee: r2(notional * Number(s.feeRate)), feeRaw };
}

/**
 * 最多几步：最大手数（按手数算，不按取到分的最大金额算：非 USD 报价时按分取整会少一步，PR #87 审查）；
 * 外汇有限额时还不能超过限额（12/02，按当前价格向下取整）
 */
function maxSteps(side: Side, s: AmountSymbol, m: AmountMarket): number {
  const byLots = Math.floor(Number(s.maxLots) / Number(s.lotStep) + 1e-9);
  if (!m.fx) return byLots;
  const unit = Number(s.contractSize) * price(side, m) * m.usdRate * Number(s.lotStep);
  return Math.min(byLots, Math.floor(fxMaxUsd(m.fx).usd / unit + 1e-9));
}

/** 金额 → 手数：按步长就近取整，不超过最大手数（和外汇限额） */
export function quoteFor(side: Side, s: AmountSymbol, m: AmountMarket, n: number): AmountQuote {
  const unit = Number(s.contractSize) * price(side, m) * m.usdRate * Number(s.lotStep);
  return quoteOf(side, s, m, Math.min(Math.round(n / unit), maxSteps(side, s, m)));
}

/**
 * 取整后实际金额（不按分取整，和服务端一样按 价格 × 手数 × 合约 × 汇率 比）不能少于本金：少了就往上加到第一个够本金的步数（不超过最大手数）；
 * 加不上去返回 null（显示"不能少于本金"）。服务端规则相同：名义 < 本金 → AMOUNT_BELOW_MARGIN（按成交价，行情变动时仍可能被拒）
 */
export function quoteNotBelow(side: Side, s: AmountSymbol, m: AmountMarket, q: AmountQuote, margin: number): AmountQuote | null {
  const perLot = Number(s.contractSize) * q.price * m.usdRate;
  if (q.lotsNum * perLot >= margin - 1e-9) return q;
  const steps = Math.ceil(margin / (perLot * Number(s.lotStep)) - 1e-9);
  if (steps > maxSteps(side, s, m)) return null;
  return quoteOf(side, s, m, steps);
}

export function marginOf(st: AmountState): number | null {
  const v = parseAmount(st.margin);
  return v !== null && !Number.isNaN(v) && v > 0 ? v : null;
}

/** 下单金额：档位 = 本金 × 倍数；自己填 = 填的数 */
export function amountFor(st: AmountState, margin: number | null): number | null {
  if (st.mode === 'snap') return margin === null ? null : r2(margin * st.k);
  return parseAmount(st.value);
}

/** 本金最多填多少（本金 + 手续费 ≤ 可用），按分二分查找 */
export function maxMargin(st: AmountState, s: AmountSymbol, m: AmountMarket): number {
  let lo = 0;
  let hi = Math.round(m.available * 100);
  const ok = (c: number) => {
    const n = amountFor(st, c / 100);
    const fee = n && n > 0 ? quoteFor(st.side, s, m, n).feeRaw : 0;
    return c / 100 + fee <= m.available + 1e-9;
  };
  while (lo < hi) {
    const mid = Math.ceil((lo + hi) / 2);
    if (ok(mid)) lo = mid;
    else hi = mid - 1;
  }
  return lo / 100;
}

/**
 * 本金"全部"（12/02 Amos 批，原型 amount-mode/all-balance）：本金能填的最大数（按分二分查找，不用公式估）。
 * 只看"上限"类条件，都随本金单调：
 * <ul>
 *   <li>本金 + 手续费 ≤ 可用。手续费按<b>生产的取整</b>算：先就近取整到步长（quoteFor），实际金额少于本金时再往上加（quoteNotBelow）——原型没有这一步；</li>
 *   <li>档位时金额 = 本金 × 倍数，不超过最大手数和外汇限额（只填到上限够用的本金，"全部"自己不制造错误）；外汇限额内能下的实际金额不能小于本金；</li>
 *   <li>自己填金额时本金不超过金额。</li>
 * </ul>
 * 一个都不满足（只会在可用只有几分钱、连手续费都不够时出现）：填满可用，交给原有的提示。可用不到 0.01 返回空（按钮置灰）。
 * 返回本金输入框的文字（整数不带小数，否则两位）。
 */
/** "全部"留的余量：max(0.01, 手续费 × 1%) */
export function allReserve(feeRaw: number): number {
  return Math.max(0.01, feeRaw * 0.01);
}

export function allMargin(st: AmountState, s: AmountSymbol, m: AmountMarket): string | null {
  if (!(m.available >= 0.01)) return null;
  const top = Math.floor(m.available * 100 + 1e-6);
  const capN = Math.min(maxNotional(st.side, s, m), m.fx ? Math.floor(fxMaxUsd(m.fx).usd * 100) / 100 : Infinity);
  const fxq = fxCapQuote(st.side, s, m);
  const ok = (c: number) => {
    const M = c / 100;
    const N = amountFor(st, M);
    if (N === null || Number.isNaN(N) || N <= 0) return M <= m.available + 1e-9;
    if (st.mode === 'snap' && N > capN + 1e-9) return false;
    if (st.mode === 'typed' && N < M) return false;
    if (fxq && M > fxq.notional + 1e-9) return false;
    const q = quoteNotBelow(st.side, s, m, quoteFor(st.side, s, m, N), M);
    if (q === null) return false;
    // 后端按成交价、不取整的手续费比（OrderService：本金 + 手续费 ≤ 可用）；显示到成交之间价格会动，留一点余量：
    // max(0.01, 手续费 × 1%)，够价格动约 1%（Amos 接受差几分钱，PR #91 审查）
    return M + q.feeRaw + allReserve(q.feeRaw) <= m.available;
  };
  let lo = 0;
  let hi = top;
  while (lo < hi) {
    const mid = Math.ceil((lo + hi) / 2);
    if (ok(mid)) lo = mid;
    else hi = mid - 1;
  }
  if (lo === 0) lo = top;
  return lo % 100 === 0 ? String(lo / 100) : (lo / 100).toFixed(2);
}

/** 校验和计算（原型 evaluate 的移植）。本金、金额都没填时没有错误也不能提交 */
/**
 * 外汇限额内按当前价格最多能下的实际金额（步数 × 每步金额，按分向下取整）和最多几步；不是外汇或没给限额为空
 */
function fxCapQuote(side: Side, s: AmountSymbol, m: AmountMarket): { steps: number; notional: number; by: 'order' | 'user' } | null {
  if (!m.fx) return null;
  const cap = fxMaxUsd(m.fx);
  const unit = Number(s.contractSize) * price(side, m) * m.usdRate * Number(s.lotStep);
  const steps = Math.floor(cap.usd / unit + 1e-9);
  return { steps, notional: Math.floor(steps * unit * 100) / 100, by: cap.by };
}

export function evaluate(st: AmountState, s: AmountSymbol, m: AmountMarket): AmountResult {
  const M = parseAmount(st.margin);
  if (M === null) return { ok: false, error: null };
  if (Number.isNaN(M) || M <= 0) return { ok: false, error: { field: 'margin', key: 'positive' } };
  // 12/02 外汇限额（PR #89 审查）：限额内连最小手数都下不了 → 一条"外汇额度不够下最小手数"；本金比限额内最多能下的还大 → 本金那里一条
  const fxq = fxCapQuote(st.side, s, m);
  if (fxq) {
    const minSteps = Math.round(Number(s.minLots) / Number(s.lotStep));
    if (fxq.steps < minSteps) return { ok: false, error: { field: 'value', key: 'fxNoRoom' } };
    if (M > fxq.notional + 1e-9) return { ok: false, error: { field: 'margin', key: 'fxMarginMax', max: fxq.notional, by: fxq.by } };
  }
  if (M > m.available) {
    const mx = maxMargin(st, s, m);
    if (mx > 0) return { ok: false, error: { field: 'margin', key: 'marginMax', max: mx } };
  }
  const N = amountFor(st, M);
  if (N === null) return { ok: false, error: null };
  if (Number.isNaN(N) || N <= 0) return { ok: false, error: { field: 'value', key: 'positive' } };
  const minN = minNotional(st.side, s, m);
  if (N < Math.max(minN, M)) {
    if (st.mode === 'snap') return { ok: false, error: { field: 'value', key: 'minSnap', min: minN } };
    return { ok: false, error: M > minN ? { field: 'value', key: 'notBelowMargin', min: M } : { field: 'value', key: 'min', min: minN } };
  }
  // 最多填：最大手数、外汇单笔上限、外汇合计还能下的，取最小的那个，一条红字写它的原因（PR #89 审查）。
  // 最大金额按分向下取整；正好填最大金额（差 1 分以内）也算没超（PR #87 审查）
  const maxN = maxNotional(st.side, s, m);
  const fxCap = m.fx ? fxMaxUsd(m.fx) : null;
  const capN = fxCap ? Math.floor(fxCap.usd * 100) / 100 : Infinity;
  if (m.fx && fxCap && capN < maxN) {
    if (N > capN + 1e-9) {
      return {
        ok: false,
        error: fxCap.by === 'order' ? { field: 'value', key: 'fxOrderMax', max: capN, limit: m.fx.orderUsd } : { field: 'value', key: 'fxUserMax', max: capN, limit: m.fx.userUsd, room: m.fx.roomUsd },
      };
    }
  } else if (N > maxN + 0.01 + 1e-9) {
    return { ok: false, error: { field: 'value', key: 'maxLots', max: maxN, lots: s.maxLots } };
  }
  const q = quoteNotBelow(st.side, s, m, quoteFor(st.side, s, m, N), M);
  if (q === null) return { ok: false, error: { field: 'value', key: 'notBelowMargin', min: M } };
  if (M + q.feeRaw > m.available + 1e-12) {
    const mx = maxMargin(st, s, m);
    // 可用连最小的本金都付不起（例如可用只有几分钱、自己填了金额）：不说"最多填 0"，说可用余额不足（PR #91 审查）
    if (mx <= 0) return { ok: false, error: { field: 'value', key: 'insufficient' } };
    return { ok: false, error: { field: 'margin', key: 'balanceMax', max: mx } };
  }
  const d = M / (q.lotsNum * Number(s.contractSize) * m.usdRate);
  const liq = st.side === 'buy' ? q.price - d : q.price + d;
  return { ok: true, margin: M, quote: q, leverage: q.notional / M, liq: liq <= 0 ? null : liq, pct: (d / q.price) * 100, profit: r2(q.notional * 0.01) };
}

/** 倍数 → 滑杆位置 0～1（档位之间按对数插值） */
export function positionOf(k: number): number {
  const n = SNAPS.length - 1;
  if (k <= SNAPS[0]) return 0;
  if (k >= SNAPS[n]) return 1;
  for (let i = 0; i < n; i++) {
    if (k < SNAPS[i + 1]) return (i + Math.log(k / SNAPS[i]) / Math.log(SNAPS[i + 1] / SNAPS[i])) / n;
  }
  return 1;
}

/** 自定义金额的倍数显示："×80"、"约 ×83.3" 的数字部分和是否"约" */
export function multLabel(k: number): { n: number; approx: boolean } {
  const n = k >= 10 ? Math.round(k) : Math.round(k * 10) / 10;
  return { n, approx: Math.abs(k - n) >= 0.005 };
}

/** 填的金额正好等于某一档 → 回到档位（刻度高亮） */
export function snapOfTyped(margin: number | null, value: string): number | null {
  const n = parseAmount(value);
  if (margin === null || n === null || Number.isNaN(n)) return null;
  for (const k of SNAPS) if (Math.abs(margin * k - n) < 0.005) return k;
  return null;
}

export function fmt(x: number, d = 2): string {
  return Number(x).toLocaleString('en-US', { minimumFractionDigits: d, maximumFractionDigits: d });
}

/** 整数金额不带小数，否则 2 位 */
export function fmtAmt(x: number): string {
  return Number.isInteger(r2(x)) ? fmt(x, 0) : fmt(x, 2);
}

/**
 * 滑杆的键盘操作：→ / ↑ / PageUp 到下一档，← / ↓ / PageDown 到上一档，Home / End 到 ×10 / ×1000。
 * 自己填的金额（不在档位上）按当前倍数找相邻的档。返回 undefined = 不是这些键；null = 已经到头。
 */
export function keySnap(key: string, k: number | null): number | null | undefined {
  const cur = k ?? SNAPS[0];
  if (key === 'Home') return SNAPS[0];
  if (key === 'End') return SNAPS[SNAPS.length - 1];
  if (key === 'ArrowRight' || key === 'ArrowUp' || key === 'PageUp') return SNAPS.find((x) => x > cur + 1e-9) ?? null;
  if (key === 'ArrowLeft' || key === 'ArrowDown' || key === 'PageDown') return [...SNAPS].reverse().find((x) => x < cur - 1e-9) ?? null;
  return undefined;
}
