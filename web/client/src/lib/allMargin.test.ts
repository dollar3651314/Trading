/**
 * 12/02 本金"全部"（原型 amount-mode/all-balance，qa.cjs 的矩阵搬过来）：可用 × 方向 × 倍数 / 自己填金额。
 * 期望在测试里独立按"上限条件"再查一遍（含生产的取整：就近取整后少于本金再往上加），检查：是最大的（多 1 分就不行）、
 * 可以下单时 本金 + 手续费 ≤ 可用、不超过最大手数和外汇限额；不能下单时只有一条错误，"全部"自己不制造本金错误（可用连手续费都不够除外），
 * 档位下不出现"最多填"。
 */
import { describe, expect, it } from 'vitest';
import { allMargin, amountFor, evaluate, maxNotional, quoteFor, quoteNotBelow, type AmountMarket, type AmountState } from './amountMode';
import { fxCaps } from './fxLimits';

const GOLD = { contractSize: '100', minLots: '0.001', maxLots: '20', lotStep: '0.001', feeRate: '0.00005' };
const SNAPS = [10, 50, 100, 200, 500, 1000];
const TYPED = ['300', '8000', '150000', '3500000'];
const BAL = [0.01, 1, 1000, 50000, 1e8];

function upperOK(st: AmountState, s: typeof GOLD, m: AmountMarket, c: number): boolean {
  const M = c / 100;
  const N = amountFor(st, M);
  if (N === null || !(N > 0)) return M <= m.available + 1e-9;
  if (st.mode === 'snap' && N > maxNotional(st.side, s, m) + 1e-9) return false;
  if (st.mode === 'typed' && N < M) return false;
  const q = quoteNotBelow(st.side, s, m, quoteFor(st.side, s, m, N), M);
  return q !== null && M + q.fee <= m.available + 1e-9;
}

describe('本金"全部"：矩阵', () => {
  for (const avail of BAL)
    for (const maxLots of ['20', '5'])
      for (const side of ['buy', 'sell'] as const)
        for (const mult of [...SNAPS.map((k) => ({ mode: 'snap' as const, k, value: '' })), ...TYPED.map((v) => ({ mode: 'typed' as const, k: 100, value: v }))]) {
          it(`可用 ${avail}、最大 ${maxLots} 手、${side}、${mult.mode === 'snap' ? '×' + mult.k : '填 ' + mult.value}`, () => {
            const s = { ...GOLD, maxLots };
            const m: AmountMarket = { bid: 4199.8, ask: 4200.21, usdRate: 1, available: avail };
            const st0: AmountState = { side, margin: '100', ...mult };
            const txt = allMargin(st0, s, m)!;
            expect(txt).toMatch(/^\d+(\.\d{2})?$/);
            const c = Math.round(Number(txt) * 100);
            const top = Math.floor(avail * 100 + 1e-6);
            const corner = !upperOK(st0, s, m, c);
            if (corner) expect(c).toBe(top);
            else if (c < top) expect(upperOK(st0, s, m, c + 1)).toBe(false);
            const r = evaluate({ ...st0, margin: txt }, s, m);
            if (r.ok) {
              expect(r.margin + r.quote.fee).toBeLessThanOrEqual(avail + 1e-9);
              expect(r.quote.lotsNum).toBeLessThanOrEqual(Number(maxLots) + 1e-9);
              expect(r.quote.notional).toBeGreaterThanOrEqual(r.margin - 0.01);
            } else {
              expect(r.error).not.toBeNull();
              if (r.error!.field === 'margin') expect(corner).toBe(true);
              if (mult.mode === 'snap') expect(['maxLots', 'fxOrderMax', 'fxUserMax']).not.toContain(r.error!.key);
            }
          });
        }
});

describe('本金"全部"：几个具体情况', () => {
  const m = (available: number): AmountMarket => ({ bid: 4199.8, ask: 4200.21, usdRate: 1, available });
  const st = (p: Partial<AmountState> = {}): AmountState => ({ side: 'buy', margin: '100', mode: 'snap', k: 100, value: '', ...p });

  it('可用不到 0.01：不能用（返回空）', () => {
    expect(allMargin(st(), GOLD, m(0))).toBeNull();
    expect(allMargin(st(), GOLD, m(0.009))).toBeNull();
  });

  it('可用 1,000、×100：本金 + 取整后的手续费 正好不超过可用；比"可用 ÷ (1 + 倍数 × 费率)"的估算准', () => {
    const v = allMargin(st(), GOLD, m(1000))!;
    const r = evaluate(st({ margin: v }), GOLD, m(1000));
    expect(r.ok).toBe(true);
    if (!r.ok) return;
    expect(r.margin + r.quote.fee).toBeLessThanOrEqual(1000);
    expect(Number(v) + 0.01 + quoteFor('buy', GOLD, m(1000), (Number(v) + 0.01) * 100).fee).toBeGreaterThan(1000);
  });

  it('碰最大手数：×1000、可用 1 亿 → 只填到 20 手够用的本金，没有错误', () => {
    const v = allMargin(st({ k: 1000 }), GOLD, m(1e8))!;
    const r = evaluate(st({ k: 1000, margin: v }), GOLD, m(1e8));
    expect(r.ok).toBe(true);
    expect(Number(v)).toBeLessThan(1e8);
  });

  it('可用很少（1 USDT ×10 不够 0.001 手）：照填，只给原有那一条"最少下单"', () => {
    const v = allMargin(st({ k: 10 }), GOLD, m(1))!;
    expect(Number(v)).toBeGreaterThan(0.9);
    const r = evaluate(st({ k: 10, margin: v }), GOLD, m(1));
    expect(r).toMatchObject({ ok: false, error: { field: 'value', key: 'minSnap' } });
  });

  it('生产的取整（原型没有）：取整后少于本金时往上加的那一步的手续费也算进去', () => {
    // 自己填金额 1,700：0.004 手只有 1,680.08，往上加到 0.005 手（2,100.11）；本金最大 = 1,700，手续费按 2,100.11 算
    const s = GOLD;
    const v = allMargin(st({ mode: 'typed', value: '1700' }), s, m(1700.1))!;
    const r = evaluate(st({ mode: 'typed', value: '1700', margin: v }), s, m(1700.1));
    expect(r.ok).toBe(true);
    if (!r.ok) return;
    expect(r.quote.lots).toBe('0.005');
    expect(r.margin + r.quote.fee).toBeLessThanOrEqual(1700.1);
  });

  it('外汇限额（#89）：档位时只填到单笔上限够用的本金，没有错误', () => {
    const fx = fxCaps({ category: 'fx' }, { maxOrderUsd: '2000', maxUserUsd: '1000000', usedUsd: '0' });
    const S = { contractSize: '100000', minLots: '0.01', maxLots: '50', lotStep: '0.01', feeRate: '0.00007' };
    const mk = (available: number): AmountMarket => ({ bid: 1.1249, ask: 1.125, usdRate: 1, available, fx });
    for (const k of [10, 100, 1000]) {
      const v = allMargin(st({ k }), S, mk(50000))!;
      const r = evaluate(st({ k, margin: v }), S, mk(50000));
      expect(r.ok ? null : r.error).toBeNull();
      if (r.ok) expect(r.quote.notional).toBeLessThanOrEqual(2000);
    }
  });
});
