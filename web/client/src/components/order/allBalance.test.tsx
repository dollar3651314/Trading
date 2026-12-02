/**
 * 12/02 本金"全部"接到真实的按金额面板：点了本金填成能下单的最大数（本金 + 手续费 ≤ 可用），按钮选中；
 * 换倍数、换买卖、自己填金额时保持选中并重算；自己改本金就取消；可用为 0 时不可点。
 */
import { fireEvent, screen, waitFor } from '@testing-library/react';
import { SYMBOL_SEEDS } from '../../mocks/data/symbols';
import { db } from '../../mocks/db';
import { emit } from '../../mocks/bus';
import { renderPage } from '../../test/renderApp';
import { forcePrice, quote } from '../../mocks/market';
import { act, within } from '@testing-library/react';
import { OrderPanel } from '../OrderPanel';

const xau = SYMBOL_SEEDS.find((s) => s.info.code === 'XAUUSD')!.info;
const num = (s: string) => Number(s.replace(/,/g, ''));

beforeEach(() => localStorage.setItem('fx.orderMode.XAUUSD', 'amount'));
afterEach(() => localStorage.removeItem('fx.orderMode.XAUUSD'));

describe('本金"全部"', () => {
  it('点了：本金填成最大数、选中；本金 + 手续费不超过可用；换倍数和买卖时保持选中并重算；自己改本金就取消', async () => {
    renderPage(<OrderPanel symbol={xau} inline />, '/trade/XAUUSD');
    const all = await screen.findByTestId('am-all');
    const margin = screen.getByTestId('am-margin') as HTMLInputElement;
    await waitFor(() => expect(all).toHaveAttribute('aria-disabled', 'false'));
    expect(all).toHaveAttribute('aria-pressed', 'false');
    fireEvent.click(all);
    expect(all).toHaveAttribute('aria-pressed', 'true');
    expect(all).toHaveClass('on');
    const at100 = num(margin.value);
    expect(at100).toBeGreaterThan(100);
    const fee = () => num(screen.getByTestId('am-fee').textContent!.replace('USDT', ''));
    const avail = num(screen.getByText(/^可用/).textContent!.replace(/[^\d.,]/g, ''));
    expect(at100 + fee()).toBeLessThanOrEqual(avail + 1e-9);
    // 换倍数：本金重算（倍数越高手续费越多，本金越小）
    fireEvent.click(screen.getByTestId('am-snap-1000'));
    expect(all).toHaveAttribute('aria-pressed', 'true');
    const at1000 = num(margin.value);
    expect(at1000).toBeLessThan(at100);
    expect(at1000 + fee()).toBeLessThanOrEqual(avail + 1e-9);
    // 换买卖：仍选中
    fireEvent.click(screen.getByRole('button', { name: '卖出' }));
    expect(all).toHaveAttribute('aria-pressed', 'true');
    // 自己改本金：取消，之后换倍数本金不再变
    fireEvent.change(margin, { target: { value: '50' } });
    expect(all).toHaveAttribute('aria-pressed', 'false');
    fireEvent.click(screen.getByTestId('am-snap-10'));
    expect(margin.value).toBe('50');
    expect(screen.queryByTestId('am-margin-err')).toBeNull();
  });

  it('可用为 0：置灰，点了不改本金', async () => {
    const saved = { ...db.account };
    const pos = db.positions.splice(0);
    const ord = db.orders.splice(0);
    try {
      Object.assign(db.account, { balance: '0.00', orderFrozen: '0.00' });
      emit({ type: 'account' });
      renderPage(<OrderPanel symbol={xau} inline />, '/trade/XAUUSD');
      const all = await screen.findByTestId('am-all');
      await waitFor(() => expect(all).toHaveAttribute('aria-disabled', 'true'));
      fireEvent.click(all);
      expect(all).toHaveAttribute('aria-pressed', 'false');
      expect(screen.getByTestId('am-margin')).toHaveValue('100');
    } finally {
      Object.assign(db.account, saved);
      db.positions.push(...pos);
      db.orders.push(...ord);
    }
  });

  it('报价跳了：保持选中，本金按新价格重算', async () => {
    renderPage(<OrderPanel symbol={xau} inline />, '/trade/XAUUSD');
    const all = await screen.findByTestId('am-all');
    await waitFor(() => expect(all).toHaveAttribute('aria-disabled', 'false'));
    fireEvent.click(screen.getByTestId('am-snap-1000'));
    fireEvent.click(all);
    const margin = screen.getByTestId('am-margin') as HTMLInputElement;
    const before = margin.value;
    const bid = Number(quote('XAUUSD')!.bid);
    act(() => forcePrice('XAUUSD', (bid * 1.3).toFixed(2)));
    await waitFor(() => expect(margin.value).not.toBe(before));
    expect(all).toHaveAttribute('aria-pressed', 'true');
  });

  it('选"全部"后真的提交：原型（和后端同样按不取整的手续费检查）接受，成交', async () => {
    renderPage(<OrderPanel symbol={xau} inline />, '/trade/XAUUSD');
    const all = await screen.findByTestId('am-all');
    await waitFor(() => expect(all).toHaveAttribute('aria-disabled', 'false'));
    fireEvent.click(screen.getByTestId('am-snap-10'));
    fireEvent.click(all);
    const before = db.positions.length;
    fireEvent.click(screen.getByTestId('am-submit'));
    const dialog = await screen.findByRole('dialog');
    fireEvent.click(within(dialog).getByRole('button', { name: '确认买入' }));
    await waitFor(() => expect(db.positions.length).toBe(before + 1));
    expect(screen.queryByText('下单被拒绝')).toBeNull();
    db.positions.splice(db.positions.findIndex((p) => p.orderMode === 'amount' && p.symbol === 'XAUUSD'), 1);
  });
});
