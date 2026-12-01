/**
 * 12/01 按金额下单（原型 B）接到真实的下单面板：黄金默认按金额（后台设置）、切换后本机记住、档位和自己填金额、一次一条错误、
 * 提交是市价 mode=amount + 本金 + 按步长的手数，不带杠杆。
 */
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { vi } from 'vitest';
import { SYMBOL_SEEDS } from '../../mocks/data/symbols';
import { renderPage } from '../../test/renderApp';
import { OrderPanel } from '../OrderPanel';
import { ApiError } from '../../api/errors';

const placed = vi.hoisted(() => [] as unknown[]);
const failNext = vi.hoisted(() => ({ err: null as unknown }));
vi.mock('../../api/trading', async (orig) => {
  const m = await orig<typeof import('../../api/trading')>();
  return {
    ...m,
    placeOrder: (req: unknown) => {
      placed.push(req);
      if (failNext.err) {
        const e = failNext.err;
        failNext.err = null;
        return Promise.reject(e);
      }
      return m.placeOrder(req as Parameters<typeof m.placeOrder>[0]);
    },
  };
});

const xau = SYMBOL_SEEDS.find((s) => s.info.code === 'XAUUSD')!.info;
const eur = SYMBOL_SEEDS.find((s) => s.info.code === 'EURUSD')!.info;

beforeEach(() => {
  localStorage.removeItem('fx.orderMode.XAUUSD');
  localStorage.removeItem('fx.orderMode.EURUSD');
  placed.length = 0;
});

describe('按金额下单（原型 B）', () => {
  it('黄金默认按金额，欧元默认按手数；切换后这台设备记住', async () => {
    const a = renderPage(<OrderPanel symbol={xau} inline />, '/trade/XAUUSD');
    expect(await screen.findByTestId('amount-form')).toBeInTheDocument();
    expect(screen.getByRole('tab', { name: '按金额' })).toHaveAttribute('aria-selected', 'true');
    fireEvent.click(screen.getByRole('tab', { name: '按手数' }));
    expect(screen.queryByTestId('amount-form')).toBeNull();
    expect(localStorage.getItem('fx.orderMode.XAUUSD')).toBe('lots');
    a.unmount();
    renderPage(<OrderPanel symbol={eur} inline />, '/trade/EURUSD');
    expect(await screen.findByRole('tab', { name: '按手数' })).toHaveAttribute('aria-selected', 'true');
  });

  it('默认本金 100 × 100；点 ×1000 档位，金额跟着本金；自己填金额显示"自定义"、不高亮刻度；填的正好是一档就回到档位', async () => {
    renderPage(<OrderPanel symbol={xau} inline />, '/trade/XAUUSD');
    const value = await screen.findByTestId('am-value');
    expect(value).toHaveValue('10,000');
    expect(screen.getByTestId('am-mult')).toHaveTextContent('×100');
    expect(screen.getByTestId('am-snap-100')).toHaveClass('on');
    fireEvent.click(screen.getByTestId('am-snap-1000'));
    expect(value).toHaveValue('100,000');
    fireEvent.change(screen.getByTestId('am-margin'), { target: { value: '50' } });
    expect(value).toHaveValue('50,000');
    // 自己填 8,000：倍数 = 8000 ÷ 50 = 160，自定义
    fireEvent.focus(value);
    fireEvent.change(value, { target: { value: '8000' } });
    fireEvent.blur(value);
    expect(screen.getByTestId('am-mult')).toHaveTextContent('×160 自定义');
    expect(screen.getByTestId('amount-form').querySelector('.am-ticks .on')).toBeNull();
    // 改本金：自定义金额不变
    fireEvent.change(screen.getByTestId('am-margin'), { target: { value: '80' } });
    expect(value).toHaveValue('8,000');
    expect(screen.getByTestId('am-mult')).toHaveTextContent('×100');
    expect(screen.getByTestId('am-snap-100')).toHaveClass('on');
  });

  it('一次只显示一条错误：本金为 0；金额少于本金', async () => {
    renderPage(<OrderPanel symbol={xau} inline />, '/trade/XAUUSD');
    fireEvent.change(await screen.findByTestId('am-margin'), { target: { value: '0' } });
    expect(screen.getByTestId('am-margin-err')).toHaveTextContent('请填大于 0 的金额');
    expect(screen.queryByTestId('am-value-err')).toBeNull();
    fireEvent.change(screen.getByTestId('am-margin'), { target: { value: '600' } });
    const value = screen.getByTestId('am-value');
    fireEvent.focus(value);
    fireEvent.change(value, { target: { value: '500' } });
    expect(screen.getByTestId('am-value-err')).toHaveTextContent('不能少于本金，最少填 600');
    expect(screen.queryByTestId('am-margin-err')).toBeNull();
    expect(screen.getByTestId('am-submit')).toHaveAttribute('aria-disabled', 'true');
  });

  it('买入显示"涨 1% 赚"和"盈利不封顶"，卖出显示"跌 1% 赚"、没有"盈利不封顶"；小结 3 行', async () => {
    renderPage(<OrderPanel symbol={xau} inline />, '/trade/XAUUSD');
    const form = await screen.findByTestId('amount-form');
    expect(within(form).getByText('涨 1% 赚')).toBeInTheDocument();
    expect(within(form).getByText('盈利不封顶')).toBeInTheDocument();
    expect(screen.getByTestId('am-notional')).toHaveTextContent(/手 · .* 倍/);
    expect(screen.getByTestId('am-liq')).toHaveTextContent('再跌');
    expect(screen.getByTestId('am-fee')).toHaveTextContent('USDT');
    fireEvent.click(within(form).getByRole('button', { name: '卖出' }));
    expect(within(form).getByText('跌 1% 赚')).toBeInTheDocument();
    expect(within(form).queryByText('盈利不封顶')).toBeNull();
    expect(screen.getByTestId('am-liq')).toHaveTextContent('再涨');
    expect(screen.getByTestId('am-submit')).toHaveTextContent('卖出 XAUUSD');
  });

  it('提交：确认后发市价单 mode=amount、本金、按步长的手数，不带杠杆', async () => {
    renderPage(<OrderPanel symbol={xau} inline />, '/trade/XAUUSD');
    fireEvent.click(await screen.findByTestId('am-submit'));
    const dialog = await screen.findByRole('dialog');
    expect(within(dialog).getByTestId('am-confirm-text')).toHaveTextContent(/用 100.00 USDT 买入 .* USDT 的黄金/);
    expect(within(dialog).getByTestId('am-confirm-text')).toHaveTextContent('不会再多亏');
    fireEvent.click(within(dialog).getByRole('button', { name: '确认买入' }));
    await waitFor(() => expect(placed).toHaveLength(1));
    const req = placed[0] as Record<string, unknown>;
    expect(req).toMatchObject({ symbol: 'XAUUSD', type: 'market', side: 'buy', mode: 'amount', margin: '100.00' });
    expect(req.lots).toMatch(/^\d+\.\d{3}$/);
    expect(req).not.toHaveProperty('leverage');
  });
});

describe('PR #87 审查', () => {
  it('滑杆可以用键盘：→ 到下一档、← 到上一档、End 到 ×1000', async () => {
    renderPage(<OrderPanel symbol={xau} inline />, '/trade/XAUUSD');
    const range = await screen.findByTestId('am-range');
    expect(screen.getByTestId('am-snap-100')).toHaveClass('on');
    fireEvent.keyDown(range, { key: 'ArrowRight' });
    expect(screen.getByTestId('am-snap-200')).toHaveClass('on');
    expect(screen.getByTestId('am-value')).toHaveValue('20,000');
    fireEvent.keyDown(range, { key: 'ArrowLeft' });
    fireEvent.keyDown(range, { key: 'ArrowLeft' });
    expect(screen.getByTestId('am-snap-50')).toHaveClass('on');
    fireEvent.keyDown(range, { key: 'End' });
    expect(screen.getByTestId('am-snap-1000')).toHaveClass('on');
  });

  it('服务端拒单"超过持仓上限"：显示成金额框下面一条红字（客户端不知道单客户上限），不弹横幅；改金额后消失', async () => {
    renderPage(<OrderPanel symbol={xau} inline />, '/trade/XAUUSD');
    failNext.err = new ApiError('positionLimit', undefined, 400);
    fireEvent.click(await screen.findByTestId('am-submit'));
    const dialog = await screen.findByRole('dialog');
    fireEvent.click(within(dialog).getByRole('button', { name: '确认买入' }));
    expect(await screen.findByTestId('am-value-err')).toHaveTextContent('超过单个账户的持仓上限');
    expect(screen.queryByText('下单被拒绝')).toBeNull();
    fireEvent.click(screen.getByTestId('am-snap-50'));
    expect(screen.queryByTestId('am-value-err')).toBeNull();
  });
});
