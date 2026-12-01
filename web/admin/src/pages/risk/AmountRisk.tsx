/**
 * 按金额的风控（12/01 Amos 批"全部按建议"，技术方案第 5、7、9 节；客户看不到，只做监控）：
 * 穿仓金额（今日、近 7 天按天 / 按品种 / 按客户）、告警线、按金额自动暂停开关（默认关）和阈值、对敲配对（同一 IP 段 / 同一设备 / 同一 KYC 证件，
 * 同品种反方向、时间窗口内开的按金额仓位）。改设置是高危操作（要原因）。提现审核页用 {@link AmountPairBox} 显示这个客户的配对。
 */
import { useCallback, type ReactNode } from 'react';
import { Link } from 'react-router-dom';
import { Button, Form, Input, InputNumber, Skeleton, Switch, Tooltip } from 'antd';
import { EditOutlined, ReloadOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getAmountRisk, updateAmountRiskSettings } from '../../api';
import type { AmountPair, PairLeg, ShortfallGroup } from '../../api/types';
import { useApi } from '../../hooks/useApi';
import { useHighRisk } from '../../hooks/useConfirmDialogs';
import { useAuth } from '../../auth/AuthContext';
import { ErrorState } from '../../components/ErrorState';
import { DataTable } from '../../components/DataTable';
import { PermButton } from '../../components/PermButton';
import { Pill } from '../../components/Pill';
import { Num } from '../../components/Num';
import { formatAmount } from '../../utils/money';
import { shortTime } from '../../utils/display';

const MONEY_RE = /^\d{1,10}(\.\d{1,2})?$/;

/** 关联方式的标签：同 IP 段（带网段）、同设备、同 KYC 证件 */
export function PairLinks({ pair }: { pair: AmountPair }) {
  const { t } = useTranslation();
  return (
    <span className="nowrap">
      {pair.links.map((l) => (
        <Pill key={l} tone="warn">
          {l === 'ip' && pair.ipPrefix ? t('amountRisk.link.ipWith', { prefix: pair.ipPrefix }) : t(`amountRisk.link.${l}`)}
        </Pill>
      ))}
    </span>
  );
}

function LegCell({ leg }: { leg: PairLeg }) {
  const { t } = useTranslation();
  return (
    <div className="user-cell">
      <b title={leg.customerName ?? ''}>
        <Link to={`/customers/${leg.customerId}`}>{leg.customerName ?? leg.customerId}</Link>
      </b>
      <small>
        <span className={leg.side === 'buy' ? 'up' : 'down'}>{t(`side.${leg.side}`)}</span> · <Num>{formatAmount(leg.notional, { decimals: 0 })}</Num> USD ·{' '}
        {t('amountRisk.marginShort', { margin: formatAmount(leg.margin) })} · <Num>{shortTime(leg.openedAt)}</Num>
      </small>
    </div>
  );
}

/** 提现审核详情里的对敲配对标记（没有配对时不显示）：只是提示审核员，不拦截 */
export function AmountPairBox({ pairs, flag, customerId }: { pairs: AmountPair[] | null | undefined; flag?: boolean; customerId: number }) {
  const { t } = useTranslation();
  // 没有风控查看权限：后端不给配对明细（里面有别的客户的名字和 IP 段），只给"有没有"
  if (!pairs?.length && flag)
    return (
      <div className="addr-box" role="group" aria-label={t('amountRisk.withdrawTitle')}>
        <b>{t('amountRisk.withdrawTitle')}</b> <Pill tone="warn">{t('amountRisk.flagOnly')}</Pill>
        <div>{t('amountRisk.flagOnlyHint')}</div>
      </div>
    );
  if (!pairs?.length) return null;
  return (
    <div className="addr-box" role="group" aria-label={t('amountRisk.withdrawTitle')}>
      <b>{t('amountRisk.withdrawTitle')}</b> <Pill tone="warn">{t('amountRisk.pairCount', { count: pairs.length })}</Pill>
      <div>{t('amountRisk.withdrawHint')}</div>
      {pairs.map((p, i) => {
        const other = p.a.customerId === customerId ? p.b : p.a;
        return (
          <div key={i}>
            <span className="num">{shortTime(p.a.openedAt)}</span> · <b>{p.symbol}</b> · {t('amountRisk.withCustomer', { name: other.customerName ?? other.customerId, id: other.customerId })} ·{' '}
            {t('amountRisk.apart', { seconds: p.secondsApart })} <PairLinks pair={p} />
          </div>
        );
      })}
    </div>
  );
}

function GroupTable({ title, rows, keyTitle, render }: { title: string; rows: ShortfallGroup[]; keyTitle: string; render?: (g: ShortfallGroup) => ReactNode }) {
  const { t } = useTranslation();
  return (
    <div>
      <div className="muted" style={{ fontSize: 12, margin: '4px 0' }}>
        {title}
      </div>
      <DataTable<ShortfallGroup>
        bare
        rowKey="key"
        dataSource={rows}
        emptyText={t('amountRisk.noShortfall')}
        columns={[
          { title: keyTitle, dataIndex: 'key', render: (_: string, g) => (render ? render(g) : <Num>{g.key}</Num>) },
          { title: t('amountRisk.amount'), dataIndex: 'amount', align: 'right', render: (v: string) => <Num className="down">{formatAmount(v)}</Num> },
          { title: t('amountRisk.count'), dataIndex: 'count', align: 'right', render: (v: number) => <Num>{v}</Num> },
        ]}
      />
    </div>
  );
}

export function AmountRiskSection() {
  const { t } = useTranslation();
  const { can } = useAuth();
  const fetcher = useCallback(() => getAmountRisk(), []);
  const { data, loading, error, reload } = useApi(fetcher);
  const hr = useHighRisk();

  const moneyField = (name: string, label: string, hint: string) => (
    <Form.Item
      name={name}
      label={label}
      required
      extra={hint}
      rules={[{ validator: (_r, v: string | undefined) => (MONEY_RE.test(String(v ?? '').trim()) ? Promise.resolve() : Promise.reject(new Error(t('amountRisk.moneyInvalid')))) }]}
    >
      <Input inputMode="decimal" suffix="USD" />
    </Form.Item>
  );

  const editSettings = () =>
    data &&
    hr.ask({
      title: t('amountRisk.editTitle'),
      description: t('amountRisk.editDesc'),
      initialValues: {
        shortfallAlertUsd: data.settings.shortfallAlertUsd,
        pauseShortfallUsd: data.settings.pauseShortfallUsd,
        pairWindowMinutes: data.settings.pairWindowMinutes,
      },
      extra: (
        <>
          {moneyField('shortfallAlertUsd', t('amountRisk.alertLine'), t('amountRisk.alertLineHint'))}
          {moneyField('pauseShortfallUsd', t('amountRisk.pauseLine'), t('amountRisk.pauseLineHint'))}
          <Form.Item name="pairWindowMinutes" label={t('amountRisk.window')} rules={[{ required: true, type: 'integer', min: 1, max: 60, message: t('amountRisk.windowInvalid') }]}>
            <InputNumber style={{ width: '100%' }} min={1} max={60} precision={0} addonAfter={t('params.minuteUnit')} />
          </Form.Item>
        </>
      ),
      onConfirm: (v) =>
        updateAmountRiskSettings(
          { shortfallAlertUsd: String(v.shortfallAlertUsd).trim(), pauseShortfallUsd: String(v.pauseShortfallUsd).trim(), pairWindowMinutes: Number(v.pairWindowMinutes) },
          v.reason,
        ),
      onDone: reload,
    });

  const toggleAutoPause = (on: boolean) =>
    data &&
    hr.ask({
      title: on ? t('amountRisk.autoPauseOn') : t('amountRisk.autoPauseOff'),
      description: on ? t('amountRisk.autoPauseOnDesc', { line: formatAmount(data.settings.pauseShortfallUsd, { decimals: 0 }) }) : t('amountRisk.autoPauseOffDesc'),
      onConfirm: (v) => updateAmountRiskSettings({ autoPause: on }, v.reason),
      onDone: reload,
    });

  const s = data?.settings;
  return (
    <div className="card card-pad" data-testid="amount-risk">
      <h2 className="card-title">
        <span>
          {t('amountRisk.title')} <span className="muted" style={{ fontSize: 12, fontWeight: 400 }}>{t('amountRisk.invisible')}</span>
        </span>
        <span>
          <Button size="small" icon={<ReloadOutlined />} onClick={reload} loading={loading} aria-label={t('common.refresh')} />{' '}
          <PermButton perm="risk:threshold" size="small" icon={<EditOutlined />} onClick={() => editSettings()} disabled={!data}>
            {t('common.edit')}
          </PermButton>
        </span>
      </h2>
      {error ? (
        <ErrorState error={error} onRetry={reload} />
      ) : !data || !s ? (
        <Skeleton active paragraph={{ rows: 4 }} />
      ) : (
        <>
          <section className="detail-grid" style={{ marginBottom: 12 }}>
            <div className="card stat">
              <div className="k">{t('amountRisk.today')}</div>
              <div className="v">
                <Num className={Number(data.shortfall.today) > 0 ? 'down' : ''}>{formatAmount(data.shortfall.today)}</Num> <span className="muted">USD</span>
              </div>
              <div className="muted">{t('amountRisk.todayHint', { amount: formatAmount(data.shortfall.todayAmount ?? '0') })}</div>
            </div>
            <div className="card stat">
              <div className="k">{t('amountRisk.alertLine')}</div>
              <div className="v">
                {Number(s.shortfallAlertUsd) > 0 ? (
                  <>
                    <Num>{formatAmount(s.shortfallAlertUsd, { decimals: 0 })}</Num> <span className="muted">USD</span>
                  </>
                ) : (
                  t('amountRisk.off')
                )}
              </div>
              <div className="muted">{t('amountRisk.alertLineHint')}</div>
            </div>
            <div className="card stat">
              <div className="k">
                {t('amountRisk.autoPause')} <span className="pill pill-danger">{t('highRisk.tag')}</span>
              </div>
              <div className="v" style={{ fontSize: 14 }}>
                <Tooltip title={can('risk:threshold') ? undefined : t('common.noPermission')}>
                  <Switch checked={s.autoPause} disabled={!can('risk:threshold')} onChange={(v) => toggleAutoPause(v)} aria-label={t('amountRisk.autoPause')} />
                </Tooltip>{' '}
                {s.autoPause ? t('common.on') : t('common.off')} ·{' '}
                {Number(s.pauseShortfallUsd) > 0 ? t('amountRisk.pauseAt', { line: formatAmount(s.pauseShortfallUsd, { decimals: 0 }) }) : t('amountRisk.pauseNever')}
              </div>
              <div className="muted">{t('amountRisk.autoPauseHint')}</div>
            </div>
            <div className="card stat">
              <div className="k">{t('amountRisk.window')}</div>
              <div className="v">{t('params.minutes', { count: s.pairWindowMinutes })}</div>
              <div className="muted">{t('amountRisk.windowHint')}</div>
            </div>
          </section>

          <h3 className="card-title" style={{ fontSize: 14 }}>
            {t('amountRisk.shortfallTitle', { days: data.shortfall.days })}
          </h3>
          <div className="amount-risk-groups">
            <GroupTable title={t('amountRisk.byDay')} keyTitle={t('amountRisk.day')} rows={data.shortfall.byDay} />
            <GroupTable title={t('amountRisk.bySymbol')} keyTitle={t('trading.symbol')} rows={data.shortfall.bySymbol} render={(g) => <b>{g.key}</b>} />
            <GroupTable
              title={t('amountRisk.byCustomer')}
              keyTitle={t('funds.user')}
              rows={data.shortfall.byCustomer}
              render={(g) => (
                <div className="user-cell">
                  <b title={g.name ?? ''}>
                    <Link to={`/customers/${g.key}`}>{g.name ?? g.key}</Link>
                  </b>
                  <small>ID {g.key}</small>
                </div>
              )}
            />
          </div>

          <h3 className="card-title" style={{ fontSize: 14 }}>
            {t('amountRisk.pairsTitle', { days: data.pairDays, count: data.pairs.length })}
          </h3>
          <div className="muted" style={{ fontSize: 12, marginBottom: 6 }}>
            {t('amountRisk.pairsHint', { minutes: s.pairWindowMinutes })}
          </div>
          <DataTable<AmountPair>
            bare
            rowKey={(p) => `${p.a.positionId}-${p.b.positionId}`}
            dataSource={data.pairs}
            emptyText={t('amountRisk.noPairs')}
            columns={[
              { title: t('trading.symbol'), dataIndex: 'symbol', render: (v: string) => <b>{v}</b> },
              { title: t('amountRisk.legA'), key: 'a', render: (_, p) => <LegCell leg={p.a} /> },
              { title: t('amountRisk.legB'), key: 'b', render: (_, p) => <LegCell leg={p.b} /> },
              { title: t('amountRisk.apartTitle'), dataIndex: 'secondsApart', align: 'right', render: (v: number) => <Num>{t('amountRisk.seconds', { count: v })}</Num> },
              { title: t('amountRisk.links'), key: 'links', render: (_, p) => <PairLinks pair={p} /> },
            ]}
          />
        </>
      )}
      {hr.element}
    </div>
  );
}
