/**
 * 12/01 按金额（原型 B，amount-mode/directions/b.html）：计算和一次一条的错误，数字和原型一致
 * （原型：黄金 bid 4,199.80 / ask 4,200.21，合约 100，步长 0.001，最大 20 手，手续费率 0.005%，可用 1,000）。
 */
import { describe, expect, it } from 'vitest';
import { evaluate, keySnap, maxMargin, maxNotional, multLabel, positionOf, quoteFor, sanitizeAmount, snapOfTyped, type AmountState } from './amountMode';

const S = { contractSize: '100', minLots: '0.001', maxLots: '20', lotStep: '0.001', feeRate: '0.00005' };
const M = { bid: 4199.8, ask: 4200.21, usdRate: 1, available: 1000 };
const st = (p: Partial<AmountState>): AmountState => ({ side: 'buy', margin: '100', mode: 'snap', k: 100, value: '', ...p });

describe('按金额：计算', () => {
  it('本金 100 × 100 买入：手数按 0.001 就近取整，实际金额、倍数、强平价、手续费、涨 1% 赚', () => {
    const r = evaluate(st({}), S, M);
    expect(r.ok).toBe(true);
    if (!r.ok) return;
    // 10,000 ÷ (4200.21 × 100 × 0.001) = 23.81 → 24 步 = 0.024 手 → 实际 10,080.50
    expect(r.quote.lots).toBe('0.024');
    expect(r.quote.notional).toBe(10080.5);
    expect(r.quote.fee).toBe(0.5);
    expect(r.leverage).toBeCloseTo(100.805, 3);
    // 强平价 = 4200.21 − 100 ÷ 2.4 = 4158.5433…；再跌 0.99%
    expect(r.liq).toBeCloseTo(4158.5433, 3);
    expect(r.pct).toBeCloseTo(0.992, 3);
    expect(r.profit).toBe(100.81);
  });

  it('卖出按 bid，强平价在上面', () => {
    const r = evaluate(st({ side: 'sell' }), S, M);
    expect(r.ok && r.liq! > 4199.8).toBe(true);
  });

  it('自己填金额：以填的为准；正好等于某一档回到档位', () => {
    const r = evaluate(st({ mode: 'typed', value: '8000' }), S, M);
    expect(r.ok && r.quote.lots).toBe('0.019');
    expect(snapOfTyped(100, '50000')).toBe(500);
    expect(snapOfTyped(100, '8000')).toBeNull();
  });

  it('正好超上限时向下取，实际金额不超过最大手数', () => {
    const q = quoteFor('buy', S, M, 8_400_420);
    expect(q.lots).toBe('20.000');
  });
});

describe('按金额：一次一条错误，写"最多 / 最少填 X"', () => {
  it('没填本金：不报错、不能提交', () => {
    expect(evaluate(st({ margin: '' }), S, M)).toEqual({ ok: false, error: null });
  });
  it('本金 0 → 请填大于 0 的金额', () => {
    expect(evaluate(st({ margin: '0' }), S, M)).toEqual({ ok: false, error: { field: 'margin', key: 'positive' } });
  });
  it('本金超过可用 → 最多填 X（留出手续费）', () => {
    const r = evaluate(st({ margin: '2000' }), S, M);
    expect(r.ok).toBe(false);
    if (r.ok || !r.error || r.error.key !== 'marginMax') throw new Error(JSON.stringify(r));
    expect(r.error.max).toBeLessThan(1000);
    expect(r.error.max).toBe(maxMargin(st({ margin: '2000' }), S, M));
  });
  it('档位金额不到最小单 → 最少下单 X，调高倍数或多填本金', () => {
    expect(evaluate(st({ margin: '1', k: 10 }), S, M)).toEqual({ ok: false, error: { field: 'value', key: 'minSnap', min: 420.03 } });
  });
  it('自己填的金额少于本金 → 不能少于本金；少于最小单 → 最少填 X', () => {
    expect(evaluate(st({ margin: '500', mode: 'typed', value: '450' }), S, M)).toEqual({ ok: false, error: { field: 'value', key: 'notBelowMargin', min: 500 } });
    expect(evaluate(st({ margin: '100', mode: 'typed', value: '300' }), S, M)).toEqual({ ok: false, error: { field: 'value', key: 'min', min: 420.03 } });
  });
  it('超过最大手数 → 最多填 X（单笔最多 20 手）', () => {
    const r = evaluate(st({ mode: 'typed', value: '9000000' }), S, M);
    expect(r).toEqual({ ok: false, error: { field: 'value', key: 'maxLots', max: 8400420, lots: '20' } });
  });
  it('本金 + 手续费超过可用 → 余额不够，最多填 X', () => {
    const r = evaluate(st({ margin: '999', k: 1000 }), S, M);
    expect(r.ok).toBe(false);
    if (r.ok || !r.error) throw new Error('应该有错');
    expect(r.error.key).toBe('balanceMax');
  });
});

describe('按金额：滑杆和输入', () => {
  it('档位位置：×10 在最左、×1000 在最右，档位之间按对数', () => {
    expect(positionOf(10)).toBe(0);
    expect(positionOf(1000)).toBe(1);
    expect(positionOf(100)).toBeCloseTo(0.4, 6);
    expect(positionOf(1500)).toBe(1);
  });
  it('自定义倍数显示：×80、约 ×83', () => {
    expect(multLabel(80)).toEqual({ n: 80, approx: false });
    expect(multLabel(83.33)).toEqual({ n: 83, approx: true });
  });
  it('输入：只留数字和一个小数点，最多 2 位小数，去千分位', () => {
    expect(sanitizeAmount('1,234.567')).toBe('1234.56');
    expect(sanitizeAmount('12a.3.4')).toBe('12.34');
  });
});

describe('PR #87 审查：取整后不少于本金、最大手数、键盘', () => {
  const big = { ...M, available: 100000 };
  it('黄金：本金 1,700、金额 1,700 → 0.004 手只有 1,680.08（少于本金），往上加到 0.005 手（2,100.11）', () => {
    const r = evaluate(st({ margin: '1700', mode: 'typed', value: '1700' }), S, big);
    expect(r.ok).toBe(true);
    if (!r.ok) return;
    expect(r.quote.lots).toBe('0.005');
    expect(r.quote.notional).toBe(2100.11);
    expect(r.leverage).toBeGreaterThanOrEqual(1);
  });

  it('EURUSD：本金 1,500、金额 1,500 → 0.01 手只有 1,080.10，往上加到 0.02 手', () => {
    const fx = { contractSize: '100000', minLots: '0.01', maxLots: '100', lotStep: '0.01', feeRate: '0.00007' };
    const r = evaluate(st({ margin: '1500', mode: 'typed', value: '1500' }), fx, { bid: 1.08, ask: 1.0801, usdRate: 1, available: 100000 });
    expect(r.ok && r.quote.lots).toBe('0.02');
    expect(r.ok && r.quote.notional).toBe(2160.2);
  });

  it('加上去会超过最大手数：只给一条"不能少于本金"', () => {
    const r = evaluate(st({ margin: '1680.09', mode: 'typed', value: '1680.09' }), { ...S, maxLots: '0.004' }, big);
    expect(r).toEqual({ ok: false, error: { field: 'value', key: 'notBelowMargin', min: 1680.09 } });
  });

  it('非 USD 报价：正好填最大金额（按分向下取整过）还是最大手数 50，不是 49.99', () => {
    const jpy = { contractSize: '100000', minLots: '0.01', maxLots: '50', lotStep: '0.01', feeRate: '0' };
    const m = { bid: 150.12, ask: 150.123, usdRate: 1 / 150.123, available: 1e9 };
    const max = maxNotional('buy', jpy, m);
    const r = evaluate(st({ margin: '10000', mode: 'typed', value: String(max) }), jpy, m);
    expect(r.ok && r.quote.lots).toBe('50.00');
    const over = evaluate(st({ margin: '10000', mode: 'typed', value: String(max + 0.02) }), jpy, m);
    expect(over.ok ? null : over.error?.key).toBe('maxLots');
  });

  it('滑杆键盘：方向键到相邻档，Home / End 到两头，到头不动；自己填的按当前倍数找相邻档', () => {
    expect(keySnap('ArrowRight', 100)).toBe(200);
    expect(keySnap('ArrowUp', 100)).toBe(200);
    expect(keySnap('ArrowLeft', 100)).toBe(50);
    expect(keySnap('PageDown', 10)).toBeNull();
    expect(keySnap('ArrowRight', 1000)).toBeNull();
    expect(keySnap('Home', 500)).toBe(10);
    expect(keySnap('End', 50)).toBe(1000);
    expect(keySnap('ArrowRight', 83.3)).toBe(100);
    expect(keySnap('ArrowLeft', 83.3)).toBe(50);
    expect(keySnap('Tab', 100)).toBeUndefined();
  });
});
