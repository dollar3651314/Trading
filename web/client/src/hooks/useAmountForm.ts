/**
 * "按金额"下单的状态（12/01 原型 B）：本金 + 滑杆档位 / 自己填的金额。计算和校验在 lib/amountMode.ts。
 * 提交：市价单，mode = amount，带本金和按步长取整的手数；不带杠杆（服务端按成交价算）。
 */
import { useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { errorKey, errorText } from '../api/errors';
import { fxCaps } from '../lib/fxLimits';
import { placeOrder } from '../api/trading';
import type { Side, SymbolInfo } from '../api/types';
import { useAccount } from '../app/contexts';
import { toNumber } from '../lib/decimal';
import { evaluate, marginOf, sanitizeAmount, snapOfTyped, type AmountState } from '../lib/amountMode';
import { usdRate } from '../lib/trading';
import { useTradeGate } from './useOrderForm';
import { useQuote } from './useQuotes';

const VALUE_REJECTS = new Set(['errors.positionLimit', 'errors.amountBelowMargin', 'errors.fxOrderLimit', 'errors.fxUserLimit']);

export function useAmountForm(symbol: SymbolInfo, initialSide: Side, onDone?: () => void) {
  const { t } = useTranslation();
  const quote = useQuote(symbol.code);
  const { metrics, account } = useAccount();
  const fx = useMemo(() => fxCaps(symbol, account?.fx), [symbol, account?.fx]);
  const gate = useTradeGate(symbol);
  const [st, setSt] = useState<AmountState>({ side: initialSide, margin: '100', mode: 'snap', k: 100, value: '' });
  const [confirm, setConfirm] = useState(false);
  const [busy, setBusy] = useState(false);
  const [reject, setReject] = useState<string | null>(null);
  /** 服务端拒单里和金额有关的（超过持仓上限、少于本金）：像原型一样显示成金额框下面的一条红字，不弹横幅（客户端不知道单客户上限、外汇限额） */
  const [valueReject, setValueReject] = useState<string | null>(null);
  const clientOrderId = useRef(crypto.randomUUID?.() ?? String(Date.now()));

  const rate = usdRate(quote);
  const available = metrics ? toNumber(metrics.available) : 0;
  const market = quote && rate ? { bid: Number(quote.bid), ask: Number(quote.ask), usdRate: Number(rate), available, fx } : null;
  const result = useMemo(() => (market ? evaluate(st, symbol, market) : { ok: false as const, error: null }), [st, symbol, market?.bid, market?.ask, market?.usdRate, market?.available, fx]); // eslint-disable-line react-hooks/exhaustive-deps

  const update = (patch: Partial<AmountState>) => {
    setSt((s) => ({ ...s, ...patch }));
    setReject(null);
    setValueReject(null);
  };

  const setSide = (side: Side) => update({ side });
  const setMargin = (raw: string) => update({ margin: sanitizeAmount(raw) });
  /** 拖滑杆、点刻度：回到档位，覆盖自己填的金额 */
  const toSnap = (k: number) => update({ mode: 'snap', k, value: '' });
  /** 自己填金额：正好等于某一档时回到档位（刻度高亮），框里保留填的字 */
  const setValue = (raw: string) => {
    const v = sanitizeAmount(raw);
    const k = snapOfTyped(marginOf(st), v);
    update(k !== null ? { mode: 'snap', k, value: v } : { mode: 'typed', value: v });
  };

  const submit = () => {
    if (gate.blocked || !result.ok) return false;
    setReject(null);
    setValueReject(null);
    setConfirm(true);
    return true;
  };

  const place = async () => {
    if (!result.ok) return;
    setBusy(true);
    try {
      await placeOrder({
        symbol: symbol.code,
        type: 'market',
        side: st.side,
        lots: result.quote.lots,
        mode: 'amount',
        margin: result.margin.toFixed(2),
        clientOrderId: clientOrderId.current,
      });
      clientOrderId.current = crypto.randomUUID?.() ?? String(Date.now());
      setConfirm(false);
      onDone?.();
    } catch (e) {
      setConfirm(false);
      const key = errorKey(e);
      // 外汇限额的拒单带上限和还能下多少（12/02）
      if (VALUE_REJECTS.has(key)) setValueReject(errorText(t, e));
      else setReject(errorText(t, e));
    } finally {
      setBusy(false);
    }
  };

  return { st, setSide, setMargin, setValue, toSnap, result, available, quote, ...gate, reject, valueReject, confirm, setConfirm, busy, submit, place };
}

export type AmountFormState = ReturnType<typeof useAmountForm>;
