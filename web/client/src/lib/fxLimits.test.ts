/** 12/02 外汇限额（Amos 选 2A）：单笔上限、合计还能下多少、按价格最多几手；按金额的"最多填"；后端拒单的文字 */
import { describe, expect, it } from 'vitest';
import { ApiError, errorText, fromServer } from '../api/errors';
import { evaluate, type AmountState } from './amountMode';
import { fxCaps, fxMaxLots, fxMaxUsd, fxProblem } from './fxLimits';

const fxLimits = { maxOrderUsd: '2000', maxUserUsd: '10000', usedUsd: '9500.555' };

describe('外汇限额的计算', () => {
  it('只有外汇品种、后端给了限额才算；还能下 = 合计上限 − 已用（按分向下取整，不小于 0）', () => {
    expect(fxCaps({ category: 'metal' }, fxLimits)).toBeNull();
    expect(fxCaps({ category: 'fx' }, null)).toBeNull();
    expect(fxCaps({ category: 'fx' }, fxLimits)).toEqual({ orderUsd: 2000, userUsd: 10000, roomUsd: 499.44 });
    expect(fxCaps({ category: 'fx' }, { ...fxLimits, usedUsd: '12000' })!.roomUsd).toBe(0);
  });

  it('最多几手：单笔和还能下的取小，按步长向下取整；EURUSD 1.0856 单笔 2,000 → 0.01 手', () => {
    const c = fxCaps({ category: 'fx' }, { ...fxLimits, usedUsd: '0' })!;
    expect(fxMaxUsd(c)).toEqual({ usd: 2000, by: 'order' });
    expect(fxMaxLots(c, 108560, '0.01')).toBeCloseTo(0.01, 10);
    const tight = fxCaps({ category: 'fx' }, fxLimits)!;
    expect(fxMaxUsd(tight)).toEqual({ usd: 499.44, by: 'user' });
    expect(fxMaxLots(tight, 108560, '0.01')).toBe(0);
    expect(fxProblem(c, 2000)).toBeNull();
    expect(fxProblem(c, 2000.01)).toBe('order');
    expect(fxProblem(tight, 500)).toBe('user');
  });
});

describe('按金额：最多填的数按外汇限额', () => {
  const S = { contractSize: '100000', minLots: '0.01', maxLots: '50', lotStep: '0.01', feeRate: '0.00007' };
  const st = (p: Partial<AmountState>): AmountState => ({ side: 'buy', margin: '20', mode: 'typed', k: 100, value: '', ...p });
  const m = (fx: ReturnType<typeof fxCaps>) => ({ bid: 1.1249, ask: 1.125, usdRate: 1, available: 100000, fx });

  it('单笔上限 2,000：填 5,000 → 一条"最多填 2,000（外汇单笔）"；填 1,500 → 0.01 手', () => {
    const fx = fxCaps({ category: 'fx' }, { ...fxLimits, usedUsd: '0' });
    expect(evaluate(st({ value: '5000' }), S, m(fx))).toEqual({ ok: false, error: { field: 'value', key: 'fxOrderMax', max: 2000, limit: 2000 } });
    const r = evaluate(st({ value: '1500' }), S, m(fx));
    expect(r.ok && r.quote.lots).toBe('0.01');
  });

  it('合计只剩 1,500：一条"最多填 1,500（外汇持仓合计，还可以下 1,500）"', () => {
    const fx = fxCaps({ category: 'fx' }, { maxOrderUsd: '5000', maxUserUsd: '10000', usedUsd: '8500' });
    expect(evaluate(st({ value: '1800' }), S, m(fx))).toEqual({ ok: false, error: { field: 'value', key: 'fxUserMax', max: 1500, limit: 10000, room: 1500 } });
  });

  it('不是外汇（没有 fx）照旧', () => {
    expect(evaluate(st({ value: '5000' }), S, m(null)).ok).toBe(true);
  });
});

describe('后端拒单的文字', () => {
  const t = (k: string, o?: Record<string, unknown>) => `${k}${o ? JSON.stringify(o) : ''}`;
  it('FX_ORDER_LIMIT / FX_USER_LIMIT 带上限和还能下多少；没有数值时用不带数的说法；POSITION_LIMIT 照旧', () => {
    const a = fromServer(400, { code: 'FX_ORDER_LIMIT', details: { limitUsd: '2000' } });
    expect(a.reason).toBe('fxOrderLimit');
    expect(errorText(t, a)).toBe('errors.fxOrderLimitN{"limit":"2,000"}');
    const b = fromServer(400, { code: 'FX_USER_LIMIT', details: { limitUsd: '10000', remainingUsd: '747.38', bad: '<b>' } });
    expect(b.details).toEqual({ limitUsd: '10000', remainingUsd: '747.38' });
    expect(errorText(t, b)).toBe('errors.fxUserLimitN{"limit":"10,000","room":"747.38"}');
    expect(errorText(t, fromServer(400, { code: 'FX_USER_LIMIT' }))).toBe('errors.fxUserLimit');
    expect(errorText(t, fromServer(400, { code: 'POSITION_LIMIT' }))).toBe('errors.positionLimit');
    expect(errorText(t, new ApiError('network'))).toBe('errors.network');
  });
});
