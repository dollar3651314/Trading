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
import { allMargin, evaluate, marginOf, sanitizeAmount, snapOfTyped, type AmountState } from '../lib/amountMode';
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
  const [raw, setSt] = useState<AmountState>({ side: initialSide, margin: '100', mode: 'snap', k: 100, value: '' });
  /** 本金"全部"选中（12/02）：本金跟着倍数、买卖、可用、价格自动重算；自己改本金就取消 */
  const [all, setAll] = useState(false);
  const [confirm, setConfirm] = useState(false);
  const [busy, setBusy] = useState(false);
  const [reject, setReject] = useState<string | null>(null);
  /** 服务端拒单里和金额有关的（超过持仓上限、少于本金）：像原型一样显示成金额框下面的一条红字，不弹横幅（客户端不知道单客户上限、外汇限额） */
  const [valueReject, setValueReject] = useState<string | null>(null);
  const clientOrderId = useRef(crypto.randomUUID?.() ?? String(Date.now()));

  const rate = usdRate(quote);
  const available = metrics ? toNumber(metrics.available) : 0;
  const market = quote && rate ? { bid: Number(quote.bid), ask: Number(quote.ask), usdRate: Number(rate), available, fx } : null;
  const allDisabled = !(available >= 0.01);
  const allOn = all && !allDisabled;
  const allValue = useMemo(() => (allOn && market ? allMargin(raw, symbol, market) : null), [allOn, raw, symbol, market?.bid, market?.ask, market?.usdRate, market?.available, fx]); // eslint-disable-line react-hooks/exhaustive-deps
  const st: AmountState = allValue !== null ? { ...raw, margin: allValue } : raw;
  const result = useMemo(() => (market ? evaluate(st, symbol, market) : { ok: false as const, error: null }), [st.side, st.margin, st.mode, st.k, st.value, symbol, market?.bid, market?.ask, market?.usdRate, market?.available, fx]); // eslint-disable-line react-hooks/exhaustive-deps

  const update = (patch: Partial<AmountState>) => {
    setSt((s) => ({ ...s, ...patch }));
    setReject(null);
    setValueReject(null);
  };

  const setSide = (side: Side) => update({ side });
  /** 自己改本金：取消"全部" */
  const setMargin = (v: string) => {
    setAll(false);
    update({ margin: sanitizeAmount(v) });
  };
  /** 点"全部"：本金填成能下单的最大数（可用不到 0.01 时不可点） */
  const chooseAll = () => {
    if (allDisabled) return;
    setAll(true);
    setReject(null);
    setValueReject(null);
  };
  /** 拖滑杆、点刻度：回到档位，覆盖自己填的金额 */
  const toSnap = (k: number) => update({ mode: 'snap', k, value: '' });
  /** 自己填金额：正好等于某一档时回到档位（刻度高亮），框里保留填的字 */
  const setValue = (raw: string) => {
    const v = sanitizeAmount(raw);
    const k = snapOfTyped(marginOf(st), v);
    // "全部"选中时把当前本金写回去，金额框改的是金额，本金接着按"全部"重算
    update(k !== null ? { mode: 'snap', k, value: v, margin: st.margin } : { mode: 'typed', value: v, margin: st.margin });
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

  return { st, all: allOn, allDisabled, chooseAll, setSide, setMargin, setValue, toSnap, result, available, quote, ...gate, reject, valueReject, confirm, setConfirm, busy, submit, place };
}

export type AmountFormState = ReturnType<typeof useAmountForm>;
