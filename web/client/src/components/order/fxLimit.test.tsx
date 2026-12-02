/**
 * 12/02 Amos 选 2A：外汇限额对客户说清楚。按手数：手数范围按单笔上限算、提示"外汇单笔最多 X USD（约 N 手）"、超了手数下面一条红字、不能提交；
 * 服务端的外汇拒单也显示在手数下面。按金额：最多填的数按限额算，一条红字。原型（mock）的 EURUSD 1.125，0.01 手约 1,125 USD。
 */
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { SYMBOL_SEEDS } from '../../mocks/data/symbols';
import { fxMock, getAccount, modifyOrder } from '../../mocks/trading';
import { renderPage } from '../../test/renderApp';
import { OrderPanel } from '../OrderPanel';
import { ModifyOrderDialog } from '../PositionDialogs';
import { db } from '../../mocks/db';

const eur = SYMBOL_SEEDS.find((s) => s.info.code === 'EURUSD')!.info;
const xau = SYMBOL_SEEDS.find((s) => s.info.code === 'XAUUSD')!.info;

beforeEach(() => {
  localStorage.setItem('fx.orderMode.EURUSD', 'lots');
  localStorage.setItem('fx.orderMode.XAUUSD', 'lots');
  // 原型账户里已经有外汇持仓：合计上限放大，只看单笔
  fxMock.limits = { maxOrderUsd: '2000', maxUserUsd: '100000000' };
});
afterEach(() => {
  fxMock.limits = null;
  localStorage.removeItem('fx.orderMode.EURUSD');
  localStorage.removeItem('fx.orderMode.XAUUSD');
});

describe('外汇限额（按手数）', () => {
  it('手数范围按单笔上限算（0.01 – 0.01），提示约几手；默认 0.10 手超了：手数下面一条红字，不能提交', async () => {
    renderPage(<OrderPanel symbol={eur} inline />, '/trade/EURUSD');
    expect(await screen.findByTestId('lots-fx-hint')).toHaveTextContent('外汇单笔最多 2,000 USD（约 0.01 手）');
    expect(document.querySelector('.lots-range')).toHaveTextContent('0.01 – 0.01');
    expect(screen.getByTestId('lots-fx-err')).toHaveTextContent('外汇单笔最多 2,000 USD');
    fireEvent.click(screen.getByRole('button', { name: /买入.*EURUSD|EURUSD.*买入/ }));
    expect(screen.queryByRole('dialog')).toBeNull();
    fireEvent.change(screen.getByLabelText('数量（手）', { exact: false }), { target: { value: '0.01' } });
    await waitFor(() => expect(screen.queryByTestId('lots-fx-err')).toBeNull());
  });

  it('合计还能下的不够：红字写上限和还能下多少', async () => {
    fxMock.limits = { maxOrderUsd: '5000', maxUserUsd: '100000000' };
    const used = Number((await getAccount()).fx!.usedUsd);
    const limit = Math.ceil(used) + 1500;
    fxMock.limits = { maxOrderUsd: '5000', maxUserUsd: String(limit) };
    renderPage(<OrderPanel symbol={eur} inline />, '/trade/EURUSD');
    await screen.findByTestId('lots-fx-hint');
    fireEvent.change(screen.getByLabelText('数量（手）', { exact: false }), { target: { value: '0.02' } });
    // 0.02 手约 2,250：没超单笔 5,000，超了合计还能下的
    const room = (limit - used).toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
    expect(screen.getByTestId('lots-fx-err')).toHaveTextContent(`外汇持仓合计最多 ${limit.toLocaleString('en-US')} USD，还可以下 ${room} USD`);
    expect(document.querySelector('.lots-range')).toHaveTextContent('0.01 – 0.01');
  });

  it('不是外汇品种不显示', async () => {
    renderPage(<OrderPanel symbol={xau} inline />, '/trade/XAUUSD');
    await screen.findByRole('button', { name: /买入.*XAUUSD|XAUUSD.*买入/ });
    expect(screen.queryByTestId('lots-fx-hint')).toBeNull();
    expect(screen.queryByTestId('lots-fx-err')).toBeNull();
  });

  it('服务端拒单 FX_ORDER_LIMIT（客户端还没拿到限额时）：显示在手数下面，带上限', async () => {
    fxMock.limits = null;
    renderPage(<OrderPanel symbol={eur} inline />, '/trade/EURUSD');
    const buy = await screen.findByRole('button', { name: /买入.*EURUSD|EURUSD.*买入/ });
    fxMock.limits = { maxOrderUsd: '2000', maxUserUsd: '100000000' };
    fireEvent.click(buy);
    const dialog = await screen.findByRole('dialog');
    fireEvent.click(within(dialog).getAllByRole('button').find((b) => /确认/.test(b.textContent ?? ''))!);
    expect(await screen.findByTestId('lots-fx-err')).toHaveTextContent('外汇单笔最多 2,000 USD');
  });
});

describe('PR #89 审查（按手数）', () => {
  it('卡在合计上限时提示写合计（不写"单笔"）', async () => {
    fxMock.limits = { maxOrderUsd: '5000000', maxUserUsd: '100000000' };
    const used = Number((await getAccount()).fx!.usedUsd);
    const limit = Math.ceil(used) + 2500;
    fxMock.limits = { maxOrderUsd: '5000000', maxUserUsd: String(limit) };
    renderPage(<OrderPanel symbol={eur} inline />, '/trade/EURUSD');
    const hint = await screen.findByTestId('lots-fx-hint');
    expect(hint).toHaveTextContent(`外汇持仓合计最多 ${limit.toLocaleString('en-US')} USD，还可以下`);
    expect(hint).toHaveTextContent('（约 0.02 手）');
    expect(hint).not.toHaveTextContent('单笔');
  });

  it('额度不够最小手数：不显示"0.01 – 0.01"和"约 0.00 手"，只说额度不足，不能提交', async () => {
    fxMock.limits = { maxOrderUsd: '500', maxUserUsd: '100000000' };
    renderPage(<OrderPanel symbol={eur} inline />, '/trade/EURUSD');
    expect(await screen.findByTestId('lots-fx-err')).toHaveTextContent('外汇额度不足，暂时不能下单');
    expect(screen.queryByTestId('lots-fx-hint')).toBeNull();
    expect(document.querySelector('.lots-range')).toHaveTextContent('—');
    fireEvent.change(screen.getByLabelText('数量（手）', { exact: false }), { target: { value: '0.01' } });
    expect(screen.getByTestId('lots-fx-err')).toHaveTextContent('外汇额度不足');
    fireEvent.click(screen.getByRole('button', { name: /买入.*EURUSD|EURUSD.*买入/ }));
    expect(screen.queryByRole('dialog')).toBeNull();
  });

  it('改挂单被外汇限额拒：弹窗里写上限（带数值）', async () => {
    fxMock.limits = { maxOrderUsd: '2000', maxUserUsd: '100000000' };
    const order = { id: 'fx-mod-1', symbol: 'EURUSD', side: 'buy' as const, lots: '0.01', leverage: 100, limitPrice: '1.10000', takeProfit: null, stopLoss: null,
      frozenMargin: '11.00', createdAt: new Date().toISOString() };
    db.orders.unshift(order as never);
    try {
      renderPage(<ModifyOrderDialog order={order as never} symbol={eur} onClose={() => {}} />, '/trade/EURUSD');
      fireEvent.change(screen.getByLabelText('数量（手）', { exact: false }), { target: { value: '0.05' } });
      fireEvent.click(screen.getByRole('button', { name: '保存' }));
      expect(await screen.findByText('外汇单笔最多 2,000 USD')).toBeInTheDocument();
    } finally {
      db.orders.splice(db.orders.findIndex((o) => o.id === 'fx-mod-1'), 1);
    }
  });
});

describe('#89 复查', () => {
  it('手数同时超过最大手数（50）和外汇限额：提交后只显示外汇那一条（更紧）', async () => {
    renderPage(<OrderPanel symbol={eur} inline />, '/trade/EURUSD');
    await screen.findByTestId('lots-fx-hint');
    fireEvent.change(screen.getByLabelText('数量（手）', { exact: false }), { target: { value: '60' } });
    fireEvent.click(screen.getByRole('button', { name: /买入.*EURUSD|EURUSD.*买入/ }));
    expect(screen.getByTestId('lots-fx-err')).toHaveTextContent('外汇单笔最多 2,000 USD');
    expect(screen.queryByText('数量超过单笔最大手数')).toBeNull();
  });

  it('原型的外汇已用含挂单；改挂单时不算被改的这一笔', async () => {
    fxMock.limits = { maxOrderUsd: '5000', maxUserUsd: '100000000' };
    const used0 = Number((await getAccount()).fx!.usedUsd);
    const order = { id: 'fx-used-1', symbol: 'EURUSD', side: 'buy' as const, lots: '0.02', leverage: 100, limitPrice: '1.10000', takeProfit: null, stopLoss: null,
      frozenMargin: '22.00', createdAt: new Date().toISOString() };
    db.orders.unshift(order as never);
    try {
      const used1 = Number((await getAccount()).fx!.usedUsd);
      expect(used1 - used0).toBeCloseTo(0.02 * 100000 * 1.1, 0);
      // 合计上限 = 已用（含这笔挂单）+ 100：改这笔挂单的价格（手数不变）不算它自己，不会被拒
      fxMock.limits = { maxOrderUsd: '5000', maxUserUsd: String(Math.ceil(used1) + 100) };
      await expect(modifyOrder('fx-used-1', { limitPrice: '1.10010', lots: '0.02' })).resolves.toBeTruthy();
    } finally {
      db.orders.splice(db.orders.findIndex((o) => o.id === 'fx-used-1'), 1);
    }
  });
});

describe('外汇限额（按金额）', () => {
  it('金额超过单笔上限：一条"最多填 2,000（外汇单笔最多 2,000 USD）"', async () => {
    localStorage.setItem('fx.orderMode.EURUSD', 'amount');
    renderPage(<OrderPanel symbol={eur} inline />, '/trade/EURUSD');
    const value = await screen.findByTestId('am-value');
    fireEvent.change(screen.getByTestId('am-margin'), { target: { value: '20' } });
    fireEvent.focus(value);
    fireEvent.change(value, { target: { value: '5000' } });
    expect(screen.getByTestId('am-value-err')).toHaveTextContent('最多填 2,000（外汇单笔最多 2,000 USD）');
    fireEvent.change(value, { target: { value: '1500' } });
    await waitFor(() => expect(screen.queryByTestId('am-value-err')).toBeNull());
  });
});
