/**
 * "按金额"下单（12/01 Amos 批的原型 B：amount-mode/directions/b.html）：
 * 买入 / 卖出 → 本金 → 买入（卖出）金额 + 滑杆 ×10～×1000 → 涨（跌）1% 赚 → 3 行小结 → 提交。
 * 拖滑杆或点刻度 = 档位（金额 = 本金 × 倍数）；自己填金额 = 自定义（显示"约 ×N 自定义"），填的正好是某一档就回到档位；
 * 改本金时档位跟着变、自定义金额不变。一次只显示一条错误。不提示高倍数、不拦一开仓就强平（Amos 定）。
 * 桌面下单面板和手机下单抽屉共用（OrderPanel、OrderSheet 顶部的"按手数 / 按金额"切换）。
 */
import { useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import type { Side, SymbolInfo } from '../../api/types';
import { useAmountForm, type AmountFormState } from '../../hooks/useAmountForm';
import { fmt, fmtAmt, keySnap, marginOf, multLabel, parseAmount, positionOf, SNAPS, type AmountError } from '../../lib/amountMode';
import { formatAmount, formatLots, formatPrice } from '../../lib/format';
import { symbolName } from '../../lib/symbol';
import { Icon } from '../Icon';
import { ConfirmDialog } from '../Modal';

const RMAX = 1000;
const SEG = RMAX / (SNAPS.length - 1);

function errorText(t: (k: string, o?: Record<string, unknown>) => string, e: AmountError): string {
  switch (e.key) {
    case 'positive':
      return t('amount.err.positive');
    case 'marginMax':
      return t('amount.err.max', { v: fmt(e.max) });
    case 'balanceMax':
      return t('amount.err.balanceMax', { v: fmt(e.max) });
    case 'insufficient':
      return t('errors.insufficientBalance');
    case 'minSnap':
      return t('amount.err.minSnap', { v: fmt(e.min) });
    case 'notBelowMargin':
      return t('amount.err.notBelowMargin', { v: fmtAmt(e.min) });
    case 'min':
      return t('amount.err.min', { v: fmt(e.min) });
    case 'maxLots':
      return t('amount.err.maxLots', { v: fmtAmt(e.max), lots: e.lots });
    case 'fxOrderMax':
      return t('amount.err.fxOrderMax', { v: fmtAmt(e.max), limit: fmtAmt(e.limit) });
    case 'fxUserMax':
      return t('amount.err.fxUserMax', { v: fmtAmt(e.max), limit: fmtAmt(e.limit), room: fmtAmt(e.room) });
    case 'fxNoRoom':
      return t('amount.err.fxNoRoom');
    case 'fxMarginMax':
      return t(e.by === 'order' ? 'amount.err.fxMarginMaxOrder' : 'amount.err.fxMarginMaxUser', { v: fmtAmt(e.max) });
  }
}

export function AmountPanel({ symbol, initialSide = 'buy', onDone }: { symbol: SymbolInfo; initialSide?: Side; onDone?: () => void }) {
  const f = useAmountForm(symbol, initialSide, onDone);
  return <AmountForm f={f} symbol={symbol} />;
}

function AmountForm({ f, symbol }: { f: AmountFormState; symbol: SymbolInfo }) {
  const { t } = useTranslation();
  const { st, result } = f;
  const buy = st.side === 'buy';
  const M = marginOf(st);
  const [valueFocused, setValueFocused] = useState(false);
  const lastPos = useRef(2 / 5);
  const err = result.ok ? null : result.error;
  const mErr = err && err.field === 'margin' ? errorText(t, err) : null;
  const vErr = (err && err.field === 'value' ? errorText(t, err) : null) ?? f.valueReject;

  // 倍数和滑杆位置
  let k: number | null = null;
  let snapIdx = -1;
  if (st.mode === 'snap') {
    k = st.k;
    snapIdx = SNAPS.indexOf(st.k as (typeof SNAPS)[number]);
  } else {
    const n = parseAmount(st.value);
    if (M !== null && n !== null && !Number.isNaN(n) && n > 0) k = n / M;
    // 自己填的金额正好是本金的某一档倍数（例如改本金后）：刻度高亮、显示档位
    if (k !== null) snapIdx = SNAPS.findIndex((x) => Math.abs(x - (k as number)) < 1e-6);
  }
  let pos = st.mode === 'snap' ? snapIdx / (SNAPS.length - 1) : k === null ? lastPos.current : positionOf(k);
  if (pos < 0) pos = 0;
  lastPos.current = pos;
  let multText = '—';
  if (k !== null) {
    if (st.mode === 'snap') multText = `×${st.k}`;
    else if (snapIdx >= 0) multText = `×${SNAPS[snapIdx]}`;
    else {
      const m = multLabel(k);
      multText = `${m.approx ? t('amount.approx') : ''}×${m.n} ${t('amount.custom')}`;
    }
  }

  // 金额框：档位时显示 本金 × 倍数（正在输入时不改写）；自定义时显示填的字
  const valueShown = valueFocused ? st.value : st.mode === 'snap' ? (M === null ? '' : fmtAmt(M * st.k)) : (() => {
    const n = parseAmount(st.value);
    return n !== null && !Number.isNaN(n) ? fmtAmt(n) : st.value;
  })();

  const verb = t(buy ? 'amount.buyAmount' : 'amount.sellAmount');
  return (
    <div className="amount-form" data-testid="amount-form" data-mode={st.mode} data-valid={result.ok ? '1' : '0'}>
      {f.notice && (
        <div className="notice warn" role="note">
          <Icon name="pause" size={14} strokeWidth={2.4} />
          {f.notice}
        </div>
      )}
      <div className="am-side" role="group" aria-label={t('order.side')}>
        {(['buy', 'sell'] as const).map((s) => (
          <button key={s} type="button" className={`${s}${st.side === s ? ' on' : ''}`} aria-pressed={st.side === s} onClick={() => f.setSide(s)}>
            {t(`side.${s}`)}
          </button>
        ))}
      </div>

      <div>
        <div className="field-label">
          <label htmlFor="am-margin">{t('amount.margin')}</label>
          <em>{t('amount.available', { v: formatAmount(f.available.toFixed(8)) })}</em>
        </div>
        {/* 框里有"全部"按钮，按钮不能放在 <label> 里（PR #91 审查）：外层用 div，输入框由上面的 <label htmlFor> 命名 */}
        <div className={`am-inp${mErr ? ' invalid' : ''}`}>
          <span className="pre">{t('amount.use')}</span>
          <input id="am-margin" inputMode="decimal" autoComplete="off" placeholder={t('amount.marginPlaceholder')} value={st.margin} onChange={(e) => f.setMargin(e.target.value)} aria-invalid={!!mErr} data-testid="am-margin" />
          <span className="suf">USDT</span>
          {/* 12/02 "全部"：本金填成能下单的最大数，选中后跟着倍数、买卖、可用重算；自己改本金就取消 */}
          <button
            type="button"
            className={`all${f.all ? ' on' : ''}`}
            aria-pressed={f.all}
            aria-disabled={f.allDisabled}
            aria-label={t('amount.allAria')}
            onClick={(e) => {
              e.preventDefault();
              f.chooseAll();
            }}
            data-testid="am-all"
          >
            {t('amount.all')}
          </button>
        </div>
        {mErr && (
          <p className="am-err" role="alert" data-testid="am-margin-err">
            {mErr}
          </p>
        )}
      </div>

      <div>
        <div className="am-row">
          <div className="l">
            <span>{verb}</span>
            <small className={k === null ? 'none' : ''} data-testid="am-mult">
              {multText}
            </small>
          </div>
          <label className={`am-amt${vErr ? ' invalid' : ''}`}>
            <input
              inputMode="decimal"
              autoComplete="off"
              placeholder={t('amount.valuePlaceholder')}
              aria-label={verb}
              value={valueShown}
              onFocus={() => {
                setValueFocused(true);
                if (st.mode === 'snap' && M !== null) f.setValue(fmtAmt(M * st.k).replace(/,/g, ''));
              }}
              onBlur={() => setValueFocused(false)}
              onChange={(e) => f.setValue(e.target.value)}
              aria-invalid={!!vErr}
              data-testid="am-value"
            />
            <span className="suf">USDT</span>
          </label>
        </div>
        <div className="am-slider">
          <div className="track">
            <div className="fill" style={{ width: `${pos * 100}%` }} />
            {SNAPS.map((s, i) => (
              <span key={s} className={`dot${i / (SNAPS.length - 1) <= pos + 1e-9 ? ' past' : ''}`} style={{ left: `${(i / (SNAPS.length - 1)) * 100}%` }} />
            ))}
          </div>
          <div className={`thumb${snapIdx < 0 ? ' free' : ''}`} style={{ left: `calc(12px + (100% - 24px) * ${pos})` }} />
          <input
            type="range"
            min={0}
            max={RMAX}
            step={1}
            value={Math.round(pos * RMAX)}
            aria-label={t('amount.multAria')}
            onChange={(e) => f.toSnap(SNAPS[Math.round(Number(e.target.value) / SEG)])}
            onKeyDown={(e) => {
              // 键盘：方向键跳到上一档 / 下一档（step 是 1，浏览器自己走一步会被吸回原档，键盘用户动不了），Home / End 到两头
              const next = keySnap(e.key, k);
              if (next === undefined) return;
              e.preventDefault();
              if (next !== null) f.toSnap(next);
            }}
            data-testid="am-range"
          />
        </div>
        <div className="am-ticks">
          {SNAPS.map((s, i) => (
            <button key={s} type="button" className={i === snapIdx ? 'on' : ''} style={{ left: `${(i / (SNAPS.length - 1)) * 100}%` }} onClick={() => f.toSnap(s)} data-testid={`am-snap-${s}`}>
              ×{s}
            </button>
          ))}
        </div>
        {vErr && (
          <p className="am-err" role="alert" data-testid="am-value-err">
            {vErr}
          </p>
        )}
      </div>

      <div className="am-gain">
        <div className="g-top">
          <span className="lead">{t(buy ? 'amount.gainUp' : 'amount.gainDown')}</span>
          {buy && <span className="tag">{t('amount.uncapped')}</span>}
        </div>
        <div className="gain">
          <span className={`num${result.ok ? '' : ' none'}`} data-testid="am-profit">
            {result.ok ? `+${fmt(result.profit)}` : '—'}
          </span>
          <span className="unit">USDT</span>
        </div>
      </div>

      <dl className="am-sum">
        <div>
          <dt>{t('amount.notional')}</dt>
          <dd data-testid="am-notional">
            {result.ok ? (
              <>
                {fmt(result.quote.notional)}
                <small>{t('amount.lotsLev', { lots: formatLots(result.quote.lots), lev: fmt(result.leverage, 1) })}</small>
              </>
            ) : (
              '—'
            )}
          </dd>
        </div>
        <div>
          <dt>{t('amount.liq')}</dt>
          <dd data-testid="am-liq">
            {!result.ok ? (
              '—'
            ) : result.liq === null ? (
              t('amount.liqNone')
            ) : (
              <>
                {formatPrice(result.liq.toFixed(symbol.digits + 2), symbol.digits)}
                <small>{t(buy ? 'amount.liqDown' : 'amount.liqUp', { pct: fmt(result.pct) })}</small>
              </>
            )}
          </dd>
        </div>
        <div>
          <dt>{t('amount.fee')}</dt>
          <dd data-testid="am-fee">{result.ok ? `${fmt(result.quote.fee)} USDT` : '—'}</dd>
        </div>
      </dl>

      {f.reject && (
        <div className="notice error" role="alert">
          <Icon name="warn" size={16} strokeWidth={2.2} />
          <div>
            <b>{t('order.rejected')}</b>
            <span>{f.reject}</span>
          </div>
        </div>
      )}
      <div className="am-foot">
        <button
          type="button"
          className={`btn btn-lg btn-block btn-${st.side}`}
          onClick={f.submit}
          disabled={f.blocked}
          aria-disabled={f.blocked || !result.ok}
          data-testid="am-submit"
        >
          {f.blockedReason === 'closed' ? t('order.btnClosed') : f.blockedReason === 'paused' ? t('order.btnPaused') : t(buy ? 'amount.submitBuy' : 'amount.submitSell', { symbol: symbol.code })}
        </button>
      </div>
      <AmountConfirm f={f} symbol={symbol} />
    </div>
  );
}

function AmountConfirm({ f, symbol }: { f: AmountFormState; symbol: SymbolInfo }) {
  const { t, i18n } = useTranslation();
  const r = f.result;
  const buy = f.st.side === 'buy';
  return (
    <ConfirmDialog
      open={f.confirm && r.ok}
      title={t('order.confirmTitle')}
      confirmText={t(buy ? 'order.confirmBuy' : 'order.confirmSell')}
      tone={f.st.side}
      busy={f.busy}
      onConfirm={f.place}
      onClose={() => f.setConfirm(false)}
    >
      {r.ok && (
        <p data-testid="am-confirm-text">
          {t(buy ? 'amount.confirmBuy' : 'amount.confirmSell', {
            margin: fmt(r.margin),
            notional: fmt(r.quote.notional),
            name: symbolName(symbol, i18n.language),
            lots: formatLots(r.quote.lots),
          })}{' '}
          {r.liq === null
            ? t('amount.confirmNoLiq', { margin: fmt(r.margin) })
            : t(buy ? 'amount.confirmLiqDown' : 'amount.confirmLiqUp', { pct: fmt(r.pct), price: formatPrice(r.liq.toFixed(symbol.digits + 2), symbol.digits), margin: fmt(r.margin) })}{' '}
          {t('amount.confirmFee', { fee: fmt(r.quote.fee) })}
        </p>
      )}
      <p className="muted small">{t('order.confirmMarketNote')}</p>
    </ConfirmDialog>
  );
}

/** "按手数 / 按金额"切换（12/01）。默认按后台设置（品种单独设置优先），客户切换后这台设备按品种记住 */
export function OrderModeTabs({ mode, onChange }: { mode: 'lots' | 'amount'; onChange: (m: 'lots' | 'amount') => void }) {
  const { t } = useTranslation();
  return (
    <div className="am-tabs" role="tablist" aria-label={t('amount.modeAria')}>
      {(['lots', 'amount'] as const).map((m) => (
        <button key={m} type="button" role="tab" aria-selected={mode === m} className={mode === m ? 'on' : ''} onClick={() => onChange(m)} data-testid={`mode-${m}`}>
          {t(m === 'lots' ? 'amount.tabLots' : 'amount.tabAmount')}
        </button>
      ))}
    </div>
  );
}
