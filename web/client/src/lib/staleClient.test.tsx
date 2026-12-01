/**
 * 12/01 旧版网页保护（生产：Mac Safari 里旧版 Service Worker 给出旧版的邮箱登录页）：
 * ① 读不到登录方式时 /login 也不显示邮箱表单（fail closed，带重试）；② 版本对照只重新加载一次；
 * ③ 新 SW 激活时，没回答 TR_PONG 的旧版页面被导航一次，回答了的新版页面不动；④ 新 SW 激活后入口页不重新加载。
 */
import { fireEvent, screen } from '@testing-library/react';
import { readFileSync } from 'node:fs';
import { Route, Routes } from 'react-router-dom';
import { vi } from 'vitest';
import { renderPage } from '../test/renderApp';
import { TelegramOnly } from '../pages/tg/TelegramOnly';
import { BUILD_ID, checkVersion, decide, reloadOnActivate } from './staleClient';

vi.mock('virtual:pwa-register', () => ({ registerSW: vi.fn() }));
const options = vi.hoisted(() => ({ fail: true }));
vi.mock('../api/auth', async (orig) => ({
  ...(await orig<typeof import('../api/auth')>()),
  getAuthOptions: () =>
    options.fail ? Promise.reject(new Error('network')) : Promise.resolve({ telegramOnly: true, botUsername: 'TradingAssistTestBot', loginMode: 'link' }),
}));

describe('TelegramOnly fail closed', () => {
  it('读不到登录方式：显示"请在 Telegram 打开"和重试，不显示邮箱表单；重试成功后照常是提示页（带机器人按钮）', async () => {
    options.fail = true;
    renderPage(
      <Routes>
        <Route path="/login" element={<TelegramOnly><div>邮箱登录表单</div></TelegramOnly>} />
      </Routes>,
      '/login',
    );
    expect(await screen.findByTestId('tg-options-failed')).toHaveTextContent('暂时连不上服务器');
    expect(screen.getByText('请在 Telegram 里打开')).toBeInTheDocument();
    expect(screen.queryByText('邮箱登录表单')).toBeNull();
    expect(screen.getByTestId('tg-freeze')).toBeInTheDocument();
    options.fail = false;
    fireEvent.click(screen.getByTestId('tg-options-retry'));
    expect(await screen.findByTestId('tg-open')).toHaveAttribute('href', 'https://t.me/TradingAssistTestBot?start=open');
    expect(screen.queryByTestId('tg-options-failed')).toBeNull();
    expect(screen.queryByText('邮箱登录表单')).toBeNull();
  });
});

describe('版本对照', () => {
  it('decide：一样 / 拿不到不动；不一样重新加载；为同一个服务器版本重新加载过就不再动（防死循环）', () => {
    expect(decide('a', 'a', null)).toBe('none');
    expect(decide('a', null, null)).toBe('none');
    expect(decide('a', 'b', null)).toBe('reload');
    expect(decide('a', 'b', 'b')).toBe('none');
    expect(decide('a', 'c', 'b')).toBe('reload');
  });

  function store(): Storage {
    const m = new Map<string, string>();
    return {
      getItem: (k: string) => m.get(k) ?? null,
      setItem: (k: string, v: string) => void m.set(k, v),
      removeItem: (k: string) => void m.delete(k),
      clear: () => m.clear(),
      key: () => null,
      get length() {
        return m.size;
      },
    };
  }

  it('checkVersion：服务器版本不一样 → 先检查 SW 更新再重新加载一次；第二次启动还是不一样 → 不再重新加载；请求不带缓存、不带 Cookie', async () => {
    const s = store();
    const fetcher = vi.fn(async () => new Response(JSON.stringify({ build: 'server-2' }), { status: 200 }));
    const reload = vi.fn();
    const updateSw = vi.fn(async () => undefined);
    expect(await checkVersion({ fetcher: fetcher as unknown as typeof fetch, store: s, reload, updateSw })).toBe('reload');
    expect(updateSw).toHaveBeenCalledTimes(1);
    expect(reload).toHaveBeenCalledTimes(1);
    expect(fetcher).toHaveBeenCalledWith('/version.json', { cache: 'no-store', credentials: 'omit' });
    expect(await checkVersion({ fetcher: fetcher as unknown as typeof fetch, store: s, reload, updateSw })).toBe('none');
    expect(reload).toHaveBeenCalledTimes(1);
  });

  it('checkVersion：版本一样、取不到（离线、404）都不动', async () => {
    const reload = vi.fn();
    const same = vi.fn(async () => new Response(JSON.stringify({ build: BUILD_ID }), { status: 200 }));
    expect(await checkVersion({ fetcher: same as unknown as typeof fetch, store: store(), reload })).toBe('none');
    const offline = vi.fn(async () => {
      throw new Error('offline');
    });
    expect(await checkVersion({ fetcher: offline as unknown as typeof fetch, store: store(), reload })).toBe('none');
    const missing = vi.fn(async () => new Response('nope', { status: 404 }));
    expect(await checkVersion({ fetcher: missing as unknown as typeof fetch, store: store(), reload })).toBe('none');
    expect(reload).not.toHaveBeenCalled();
  });

  it('新 SW 激活后：入口页 /tg、/tg-link、/tg-check 不重新加载（本来就不走缓存，重新加载会丢掉一次性令牌），别的页面重新加载', () => {
    expect(reloadOnActivate('/tg-link')).toBe(false);
    expect(reloadOnActivate('/tg')).toBe(false);
    expect(reloadOnActivate('/tg-check')).toBe(false);
    expect(reloadOnActivate('/markets')).toBe(true);
    expect(reloadOnActivate('/login')).toBe(true);
    expect(reloadOnActivate('/tg/freeze')).toBe(false);
  });
});

describe('新 SW 激活时换掉旧版页面（public/push-sw.js）', () => {
  /** 在假的 Service Worker 全局里执行 push-sw.js */
  function loadSw(clients: unknown[]) {
    const listeners: Record<string, (e: unknown) => void> = {};
    const sw: Record<string, unknown> = {
      addEventListener: (t: string, f: (e: unknown) => void) => (listeners[t] = f),
      clients: { claim: vi.fn(async () => undefined), matchAll: vi.fn(async () => clients) },
      registration: {},
    };
    const code = readFileSync('public/push-sw.js', 'utf8');
    new Function('self', code)(sw);
    return { sw: sw as { trReplaceLegacyPages: (ms: number) => Promise<void> }, listeners };
  }

  function page(url: string, answers: boolean) {
    return {
      url,
      navigate: vi.fn(async () => undefined),
      postMessage: vi.fn((msg: { type: string }, ports: MessagePort[]) => {
        if (answers && msg.type === 'TR_PING') ports[0].postMessage({ type: 'TR_PONG', build: 'new' });
      }),
    };
  }

  it('旧版页面（不回答）导航到当前地址一次；新版页面（回答 TR_PONG）不动；注册了 activate', async () => {
    const legacy = page('https://app.example.test/tg-link?p=markets#t=abc', false);
    const fresh = page('https://app.example.test/markets', true);
    const { sw, listeners } = loadSw([legacy, fresh]);
    expect(listeners.activate).toBeTypeOf('function');
    await sw.trReplaceLegacyPages(200);
    expect(legacy.navigate).toHaveBeenCalledTimes(1);
    expect(legacy.navigate).toHaveBeenCalledWith('https://app.example.test/tg-link?p=markets#t=abc');
    expect(fresh.navigate).not.toHaveBeenCalled();
  });
});
