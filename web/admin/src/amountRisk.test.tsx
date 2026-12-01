/**
 * 12/01 按金额（PR3 后台 + 风控）：风控页的穿仓金额和对敲配对、自动暂停开关（默认关，高危）、提现审核详情的配对标记、
 * 交易参数和品种页的默认下单方式、交易监控里的"按金额"标记和穿仓金额。页面跑模拟数据（mock）模式；真实接口的路径和请求体也在这里测。
 */
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import * as real from './api/real';
import { listSymbols, listWithdrawals } from './api';
import * as db from './mocks/data/db';
import { fakeFetch } from './test/fakeFetch';
import { renderAs } from './test/render';
import { RiskPage } from './pages/risk/RiskPage';
import { WithdrawalsPage } from './pages/funds/WithdrawalsPage';
import { ParamsPage } from './pages/params/ParamsPage';
import { PositionsPage } from './pages/trading/PositionsPage';
import { SymbolsPage } from './pages/market/SymbolsPage';

/** 高危弹窗：填原因、勾确认、点按钮 */
function confirmHighRisk(dialog: HTMLElement, reason: string, ok: string) {
  const boxes = within(dialog).getAllByRole('textbox');
  fireEvent.change(boxes[boxes.length - 1], { target: { value: reason } });
  const checks = within(dialog).getAllByRole('checkbox');
  fireEvent.click(checks[checks.length - 1]);
  fireEvent.click(within(dialog).getByRole('button', { name: ok }));
}

describe('真实接口', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('GET /risk/amount；PUT /risk/amount-settings 只带传了的字段和原因', async () => {
    const { calls } = fakeFetch({ 'GET /api/admin/risk/amount': { body: db.amountRisk }, 'PUT /api/admin/risk/amount-settings': { body: db.amountRisk } });
    const r = await real.getAmountRisk();
    expect(r.pairs[0].links).toEqual(['ip', 'device']);
    await real.updateAmountRiskSettings({ autoPause: true }, '演练');
    await real.updateAmountRiskSettings({ shortfallAlertUsd: '2000', pauseShortfallUsd: '0', pairWindowMinutes: 30 }, '调整');
    expect(calls.slice(1).map((c) => c.body)).toEqual([
      { autoPause: true, reason: '演练' },
      { shortfallAlertUsd: '2000', pauseShortfallUsd: '0', pairWindowMinutes: 30, reason: '调整' },
    ]);
  });

  it('默认下单方式：交易参数带 defaultOrderMode；品种 PUT 空字符串 = 跟全局', async () => {
    const { calls } = fakeFetch({ 'PUT /api/admin/params': { body: {} }, 'PUT /api/admin/symbols/EURUSD': { body: {} } });
    await real.updateTradingParams({ marginCallLevel: '100', marginCallThrottleMinutes: 30, defaultOrderMode: 'amount' }, '全部按金额');
    await real.updateSymbol('EURUSD', { defaultOrderMode: '' }, '跟全局');
    expect(calls[0].body).toEqual({ marginCallLevel: '100', marginCallThrottleMinutes: 30, defaultOrderMode: 'amount', reason: '全部按金额' });
    expect(calls[1].body).toEqual({ defaultOrderMode: '', reason: '跟全局' });
  });
});

describe('风控页：按金额风控', () => {
  it('显示今日穿仓、按天 / 品种 / 客户、对敲配对和关联方式；自动暂停默认关，打开要高危确认', async () => {
    const saved = structuredClone(db.amountRisk.settings);
    try {
      renderAs(<RiskPage />);
      const box = await screen.findByTestId('amount-risk');
      await within(box).findByText('今日穿仓（UTC）');
      expect(box).toHaveTextContent('412.35');
      expect(box).toHaveTextContent('穿仓金额（近 7 天）');
      expect(box).toHaveTextContent('对敲配对（近 7 天，1 对）');
      expect(within(box).getByText('同 IP 段 203.0.113.*')).toBeInTheDocument();
      expect(within(box).getByText('同设备')).toBeInTheDocument();
      expect(box).toHaveTextContent('89 秒');
      const sw = within(box).getByRole('switch', { name: '按金额自动暂停' });
      expect(sw).not.toBeChecked();
      fireEvent.click(sw);
      const dialog = await screen.findByRole('dialog');
      expect(dialog).toHaveTextContent('打开按金额自动暂停');
      expect(dialog).toHaveTextContent('5,000 USD');
      confirmHighRisk(dialog, '周末前收紧', '确认执行');
      await waitFor(() => expect(db.amountRisk.settings.autoPause).toBe(true));
      await waitFor(() => expect(within(screen.getByTestId('amount-risk')).getByRole('switch', { name: '按金额自动暂停' })).toBeChecked());
      expect(db.auditLogs.some((a) => a.action === 'risk.amount_settings' && a.reason === '周末前收紧')).toBe(true);
    } finally {
      Object.assign(db.amountRisk.settings, saved);
    }
  }, 30_000);

  it('改设置：金额格式不对不能提交；改好立即显示', async () => {
    const saved = structuredClone(db.amountRisk.settings);
    try {
      renderAs(<RiskPage />);
      const box = await screen.findByTestId('amount-risk');
      fireEvent.click(await within(box).findByRole('button', { name: /编\s*辑/ }));
      const dialog = await screen.findByRole('dialog');
      const alert = within(dialog).getByLabelText('穿仓告警线');
      fireEvent.change(alert, { target: { value: '1.234' } });
      confirmHighRisk(dialog, '调整', '确认执行');
      expect(await within(dialog).findByText('请输入不小于 0 的金额，最多 2 位小数')).toBeInTheDocument();
      fireEvent.change(alert, { target: { value: '2500' } });
      fireEvent.click(within(dialog).getByRole('button', { name: '确认执行' }));
      await waitFor(() => expect(db.amountRisk.settings.shortfallAlertUsd).toBe('2500'));
    } finally {
      Object.assign(db.amountRisk.settings, saved);
    }
  }, 30_000);
});

describe('提现审核：对敲配对标记', () => {
  it('有配对的客户在详情里标出对方和关联方式（只是提示）', async () => {
    const page = (await listWithdrawals({ page: 1, pageSize: 8, status: 'open' })).items;
    const hit = page.find((x) => page.filter((y) => y.customerName === x.customerName).length === 1)!;
    const pair = db.amountRisk.pairs[0];
    const saved = structuredClone(pair.a);
    try {
      Object.assign(pair.a, { customerId: hit.customerId, customerName: hit.customerName });
      renderAs(<WithdrawalsPage />);
      fireEvent.click((await screen.findAllByText(hit.customerName))[0]);
      const box = await screen.findByRole('group', { name: '对敲配对标记' });
      expect(box).toHaveTextContent('1 对');
      expect(box).toHaveTextContent(`对方 ${pair.b.customerName}（ID ${pair.b.customerId}）`);
      expect(box).toHaveTextContent('同 IP 段 203.0.113.*');
      expect(box).toHaveTextContent('只是提示');
    } finally {
      Object.assign(pair.a, saved);
    }
  }, 30_000);
});

describe('提现审核：没有风控查看权限', () => {
  it('财务只读（有出金查看、没有风控查看）只看到"有疑似对敲标记"，看不到对方名字和 IP 段', async () => {
    const page = (await listWithdrawals({ page: 1, pageSize: 8, status: 'open' })).items;
    const hit = page.find((x) => page.filter((y) => y.customerName === x.customerName).length === 1)!;
    const pair = db.amountRisk.pairs[0];
    const saved = structuredClone(pair.a);
    try {
      Object.assign(pair.a, { customerId: hit.customerId, customerName: hit.customerName });
      renderAs(<WithdrawalsPage />, { adminId: 5 });
      fireEvent.click((await screen.findAllByText(hit.customerName))[0]);
      const box = await screen.findByRole('group', { name: '对敲配对标记' });
      expect(box).toHaveTextContent('有疑似对敲标记');
      expect(box).not.toHaveTextContent(pair.b.customerName!);
      expect(box).not.toHaveTextContent('203.0.113');
    } finally {
      Object.assign(pair.a, saved);
      // renderAs 改了当前身份：恢复成负责人，免得影响后面的用例
      renderAs(<div />);
    }
  }, 30_000);
});

describe('默认下单方式', () => {
  it('交易参数页显示全局默认（按手数），改成按金额要高危确认', async () => {
    const saved = structuredClone(db.tradingParams);
    try {
      renderAs(<ParamsPage />);
      expect(await screen.findByTestId('default-order-mode')).toHaveTextContent('按手数');
      fireEvent.click(screen.getByRole('button', { name: /编\s*辑/ }));
      const dialog = await screen.findByRole('dialog');
      fireEvent.mouseDown(within(dialog).getByRole('combobox', { name: '默认下单方式' }));
      fireEvent.click(await screen.findByTitle('按金额'));
      confirmHighRisk(dialog, '全部按金额', '确认执行');
      await waitFor(() => expect(db.tradingParams.defaultOrderMode).toBe('amount'));
    } finally {
      Object.assign(db.tradingParams, saved);
    }
  }, 30_000);

  it('品种页：有"默认下单方式"一列，没单独设置的显示跟全局；黄金单独设成按金额', async () => {
    renderAs(<SymbolsPage />);
    expect(await screen.findByRole('columnheader', { name: '默认下单方式' })).toBeInTheDocument();
    expect((await screen.findAllByText('跟全局')).length).toBeGreaterThan(0);
    const gold = (await listSymbols({ page: 1, pageSize: 20, keyword: 'XAUUSD' })).items[0];
    expect(gold.defaultOrderMode).toBe('amount');
  }, 30_000);
});

describe('交易监控', () => {
  it('持仓列表标出按金额（倍数是小数）；已平仓显示穿仓金额', async () => {
    renderAs(<PositionsPage />);
    const tag = (await screen.findAllByTestId('mode-amount'))[0];
    expect(tag.closest('tr')).toHaveTextContent('998.7x');
    fireEvent.click(await screen.findByText('已平仓'));
    await waitFor(() => expect(screen.getByText('穿仓金额')).toBeInTheDocument());
    const liq = db.closedPositions.find((p) => p.shortfall)!;
    // 第一页里有这一条时能看到金额（分页按平仓时间）
    if (screen.queryByText(liq.id)) expect(screen.getByText(liq.id).closest('tr')).toHaveTextContent('412.35');
  }, 30_000);
});
