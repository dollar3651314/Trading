/**
 * 下单表单的状态和逻辑，桌面下单面板（OrderPanel）和手机下单抽屉（OrderSheet）共用，计算口径只有一份。
 * 市价 / 限价；买入按 ask、卖出按 bid；数量（手，按品种最小手数和步长，12/01 起黄金 0.001）、杠杆（不超过品种上限）；
 * 两种订单都可以带止盈止损；提交前二次确认；被拒时显示具体原因。
 */
import { useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { errorKey, errorText } from '../api/errors';
import { fxCaps, fxMaxLots, fxMaxUsd, fxProblem } from '../lib/fxLimits';
import { placeOrder } from '../api/trading';
import type { Side, SymbolInfo } from '../api/types';
import { useAccount, useToast } from '../app/contexts';
import { add, cmp, dec, isDecimalString, mul, sub, toFixed, toNumber, toPlain, ZERO, type Dec } from '../lib/decimal';
import { formatAmount, formatLots, formatPrice, lotDecimals } from '../lib/format';
import { estimateOrder, execPrice, pnlAt, usdRate } from '../lib/trading';
import { hasErrors, sanitizeLots, validateOrder, type FieldErrors, type OrderForm } from '../lib/validators';
import { useQuote } from './useQuotes';
import { useQuoteAvailable } from './useQuoteStatus';

export const LOT_CHIPS = ['0.01', '0.10', '0.50', '1.00', '2.00'];

/** 杠杆快捷档位：不超过品种上限的最高三档常用值 + 上限本身 */
export function leverageChips(max: number): number[] {
  const base = [10, 20, 50, 100, 200, 500].filter((x) => x < max);
  return [...base.slice(-3), max];
}

export function useOrderForm(symbol: SymbolInfo, initialSide: Side, onDone?: () => void) {
  const { t } = useTranslation();
  const toast = useToast();
  const quote = useQuote(symbol.code);
  const { metrics, account } = useAccount();
  const [form, setForm] = useState<OrderForm>({
    type: 'market',
    side: initialSide,
    lots: '0.10',
    leverage: String(Math.min(50, symbol.maxLeverage)),
    limitPrice: '',
    tpOn: false,
    takeProfit: '',
    slOn: false,
    stopLoss: '',
  });
  const [submitted, setSubmitted] = useState(false);
  const [confirm, setConfirm] = useState(false);
  const [busy, setBusy] = useState(false);
  const [reject, setReject] = useState<string | null>(null);
  /** 服务端外汇限额拒单（12/02）：显示在手数下面，不弹横幅 */
  const [lotsReject, setLotsReject] = useState<string | null>(null);
  const clientOrderId = useRef(crypto.randomUUID?.() ?? String(Date.now()));

  const set = <K extends keyof OrderForm>(k: K, v: OrderForm[K]) => {
    setForm((f) => ({ ...f, [k]: v }));
    setReject(null);
    setLotsReject(null);
  };

  const marketPrice = quote ? execPrice(form.side, quote) : null;
  const refPrice = form.type === 'market' ? marketPrice : form.limitPrice;
  const formErrors: FieldErrors<keyof OrderForm> = useMemo(() => validateOrder(form, symbol, marketPrice), [form, symbol, marketPrice]);

  // 没有汇率时（后端暂时取不到）不算预估，页面显示"—"
  const rate = usdRate(quote);
  const est = useMemo(() => {
    if (!quote || !rate || !refPrice || !isDecimalString(refPrice) || !isDecimalString(form.lots) || !/^\d+$/.test(form.leverage)) return null;
    const lev = Number(form.leverage);
    // 手数为 0 或杠杆无效时不显示预估（强平价 0.00 会误导）
    if (lev < 1 || cmp(dec(form.lots), ZERO) <= 0) return null;
    return estimateOrder({ symbol, price: dec(refPrice), lots: dec(form.lots), leverage: lev, side: form.side, quoteToUsd: rate });
  }, [quote, rate, refPrice, form.lots, form.leverage, form.side, symbol]);

  // 12/02 外汇限额（Amos 选 2A）：按当前价格最多能下几手、超了的红字；后端照样检查
  const fx = useMemo(() => fxCaps(symbol, account?.fx), [symbol, account?.fx]);
  const perLotUsd = rate && refPrice && isDecimalString(refPrice) ? Number(refPrice) * Number(symbol.contractSize) * Number(rate) : null;
  const fxLots = fx && perLotUsd ? fxMaxLots(fx, perLotUsd, symbol.lotStep) : null;
  const usdText = (n: number) => formatAmount(String(n), { dp: Number.isInteger(n) ? 0 : 2 });
  // 限额内连最小手数都下不了：不显示"0.01 – 0.01""约 0.00 手"，只说额度不足，不能提交（PR #89 审查）
  const fxNoRoom = fxLots !== null && fxLots < Number(symbol.minLots) - 1e-12;
  const fxLotsText = fxLots === null ? '—' : formatLots(toFixed(dec(String(fxLots)), lotDecimals(symbol)));
  const fxBy = fx ? fxMaxUsd(fx).by : null;
  const fxHint = !fx || fxNoRoom
    ? null
    : fxBy === 'user'
      ? t('order.fxHintUser', { limit: usdText(fx.userUsd), room: usdText(fx.roomUsd), lots: fxLotsText })
      : t('order.fxHint', { limit: usdText(fx.orderUsd), lots: fxLotsText });
  const fxWhich = fx && est ? fxProblem(fx, toNumber(est.notional)) : null;
  const fxError = fxNoRoom
    ? t('order.fxNoRoom')
    : fxWhich === 'order'
      ? t('errors.fxOrderLimitN', { limit: usdText(fx!.orderUsd) })
      : fxWhich === 'user'
        ? t('errors.fxUserLimitN', { limit: usdText(fx!.userUsd), room: usdText(fx!.roomUsd) })
        : null;
  /** 手数范围的上限：品种最大手数，外汇再按限额；额度不足时为空（范围显示"—"） */
  const lotsMaxShown: string | null = fxNoRoom ? null : fxLots !== null && fxLots < Number(symbol.maxLots) ? toFixed(dec(String(fxLots)), lotDecimals(symbol)) : symbol.maxLots;
  /** 手数下面的那一条：表单校验的错误优先，其次外汇限额（提前显示），再其次服务端的外汇拒单 */
  // 手数同时超过品种最大手数和外汇限额时，外汇限额更紧，只显示外汇那一条（#89 复查）
  const errors: FieldErrors<keyof OrderForm> = useMemo(() => {
    if (!fxError || !formErrors.lots?.length || !formErrors.lots.every((k) => k === 'validation.lotsMax')) return formErrors;
    const { lots: _drop, ...rest } = formErrors; // eslint-disable-line @typescript-eslint/no-unused-vars
    return rest;
  }, [formErrors, fxError]);
  const shown = submitted ? errors : {};
  const lotsExtra = errors.lots?.length ? null : (fxError ?? lotsReject);

  /** 按当前手数，价格到 v 时的预计盈亏 */
  const expected = (v: string): Dec | null => {
    if (!est || !rate || !isDecimalString(v) || !isDecimalString(form.lots)) return null;
    return pnlAt(form.side, est.price, dec(v), dec(form.lots), symbol.contractSize, rate);
  };

  const setLots = (raw: string) => set('lots', sanitizeLots(form.lots, raw, lotDecimals(symbol)));

  const stepLots = (dir: 1 | -1) => {
    const cur = isDecimalString(form.lots) ? dec(form.lots) : dec(symbol.minLots);
    let next = dir > 0 ? add(cur, dec(symbol.lotStep)) : sub(cur, dec(symbol.lotStep));
    if (cmp(next, dec(symbol.minLots)) < 0) next = dec(symbol.minLots);
    if (cmp(next, dec(symbol.maxLots)) > 0) next = dec(symbol.maxLots);
    set('lots', toFixed(next, lotDecimals(symbol)));
  };

  const setType = (v: OrderForm['type']) => {
    set('type', v);
    if (v === 'limit' && !form.limitPrice && marketPrice) set('limitPrice', marketPrice);
  };

  /** 打开止盈或止损时，默认填在参考价 ±1% 处，方向符合止盈止损规则 */
  const toggleTpSl = (k: 'takeProfit' | 'stopLoss', on: boolean) => {
    set(k === 'takeProfit' ? 'tpOn' : 'slOn', on);
    if (on && !form[k] && refPrice && isDecimalString(refPrice)) {
      const above = (k === 'takeProfit') === (form.side === 'buy');
      set(k, toFixed(mul(dec(refPrice), dec(above ? '1.01' : '0.99')), symbol.digits));
    }
  };

  const submit = () => {
    setSubmitted(true);
    setReject(null);
    setLotsReject(null);
    if (hasErrors(errors) || fxError) return false;
    setConfirm(true);
    return true;
  };

  const place = async () => {
    setBusy(true);
    try {
      const r = await placeOrder({
        symbol: symbol.code,
        type: form.type,
        side: form.side,
        lots: toPlain(dec(form.lots), lotDecimals(symbol)),
        leverage: Number(form.leverage),
        limitPrice: form.type === 'limit' ? form.limitPrice.trim() : undefined,
        takeProfit: form.tpOn ? form.takeProfit.trim() : undefined,
        stopLoss: form.slOn ? form.stopLoss.trim() : undefined,
        clientOrderId: clientOrderId.current,
      });
      clientOrderId.current = crypto.randomUUID?.() ?? String(Date.now());
      setConfirm(false);
      setSubmitted(false);
      // 市价成交的提示由推送（站内信）展示；挂单在这里提示
      if (r.kind === 'pending') toast.show({ tone: 'success', title: t('order.pendingPlaced'), body: `${symbol.code} ${t(`side.${form.side}`)} ${formatLots(form.lots)} @ ${formatPrice(form.limitPrice, symbol.digits)}` });
      onDone?.();
    } catch (e) {
      setConfirm(false);
      const key = errorKey(e);
      if (key === 'errors.fxOrderLimit' || key === 'errors.fxUserLimit') setLotsReject(errorText(t, e));
      else setReject(errorText(t, e));
    } finally {
      setBusy(false);
    }
  };

  const { blocked, blockedReason, notTradable, notice } = useTradeGate(symbol);

  return {
    form,
    set,
    setLots,
    stepLots,
    setType,
    toggleTpSl,
    quote,
    marketPrice,
    refPrice,
    errors,
    shown,
    submitted,
    est,
    expected,
    available: metrics?.available ?? ZERO,
    notice,
    blocked,
    blockedReason,
    notTradable,
    reject,
    fxHint,
    lotsMaxShown,
    lotsExtra,
    confirm,
    setConfirm,
    busy,
    submit,
    place,
    hasErrors: hasErrors(errors) || !!fxError,
  };
}

export type OrderFormState = ReturnType<typeof useOrderForm>;

/**
 * 能不能下单（按手数、按金额共用）：
 * 第 3 批（原型 P3）：暂无报价（报价服务中断）、该品种暂不开放交易（没有交易用途授权）时下单按钮灰；
 * 暂停开仓、休市时也不能下单（C140：按钮写清为什么点不了；TG 机器人第 3 批审查）。平仓走持仓的平仓流程，不受影响
 */
export function useTradeGate(symbol: SymbolInfo) {
  const { t } = useTranslation();
  const quoteAvailable = useQuoteAvailable();
  const notTradable = symbol.tradable === false;
  const blockedReason: 'paused' | 'closed' | null = !symbol.tradingOpen ? 'closed' : symbol.openPaused ? 'paused' : null;
  const blocked = notTradable || !quoteAvailable || blockedReason !== null;
  const notice = !quoteAvailable
    ? t('order.noticeNoQuote')
    : notTradable
      ? t('order.noticeNotTradable')
      : !symbol.tradingOpen
        ? t('order.noticeClosed')
        : symbol.openPaused
          ? t('order.noticePaused')
          : null;
  return { blocked, blockedReason, notTradable, notice };
}

/** 止盈止损的一行摘要："止盈 4,180.00 · 止损 未设置" */
export function tpSlSummary(f: OrderFormState, symbol: SymbolInfo, t: (k: string) => string): string {
  const one = (on: boolean, v: string) => (on && isDecimalString(v) ? formatPrice(v, symbol.digits) : t('order.notSet'));
  if (!f.form.tpOn && !f.form.slOn) return t('order.notSet');
  return `${t('positions.tpShort')} ${one(f.form.tpOn, f.form.takeProfit)} · ${t('positions.slShort')} ${one(f.form.slOn, f.form.stopLoss)}`;
}
