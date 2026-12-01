/**
 * 旧版网页保护（12/01 生产：Amos 的 Mac Safari 里有旧版本的 Service Worker，点机器人按钮打开 /tg-link 看到的是旧版的邮箱登录页；
 * 后端一直是关着的，清掉 Safari 的网站数据后就好了）。三层：
 * <ol>
 *   <li><b>新的 Service Worker 接管后马上换页面</b>：注册用 vite-plugin-pwa 的 registerSW（autoUpdate：新 SW skipWaiting + clientsClaim），
 *       新 SW 激活后重新加载一次（入口页 /tg、/tg-link、/tg-check 不重新加载——它们本来就不走缓存，重新加载会丢掉一次性令牌）；
 *       回到前台时顺手检查 sw.js 有没有更新。</li>
 *   <li><b>版本号对照</b>：启动时取 /version.json（不缓存），和打包进来的构建编号不一样就让 SW 检查更新、重新加载<b>一次</b>
 *       （sessionStorage 记下为哪个服务器版本重新加载过，防止死循环）。</li>
 *   <li><b>回答新 SW 的"你是新版吗"</b>：新 SW 激活时给每个页面发 TR_PING（public/push-sw.js），新版页面回 TR_PONG；
 *       没回答的是旧版页面（旧代码里没有这段），新 SW 把它导航到当前地址，换成新版。这是给<b>已经装在客户浏览器里的旧 SW</b> 用的：
 *       旧 SW 的代码改不了，只能靠浏览器在导航时检查 sw.js、装上新 SW 后由新 SW 动手。</li>
 * </ol>
 * 都是尽力而为：失败（离线、浏览器不支持）不影响页面使用。
 */
import { registerSW } from 'virtual:pwa-register';

export const BUILD_ID: string = typeof __BUILD_ID__ === 'string' ? __BUILD_ID__ : 'dev';
const GUARD_KEY = 'fx.versionReload';
/** 新 SW 激活后不重新加载的入口页（本来就不走 SW 缓存；重新加载会丢掉地址里的一次性令牌） */
const ENTRY = /^\/(tg-link|tg-check|tg)(\/|$)/;

/** 版本对照的决定：一样或拿不到不动；不一样、这个服务器版本还没重新加载过 → 重新加载；重新加载过还不一样 → 不再动（防死循环） */
export function decide(built: string, server: string | null | undefined, reloadedFor: string | null): 'none' | 'reload' {
  if (!server || server === built) return 'none';
  return reloadedFor === server ? 'none' : 'reload';
}

/** 新 SW 激活后要不要重新加载这个页面 */
export function reloadOnActivate(pathname: string): boolean {
  return !ENTRY.test(pathname);
}

function storage(): Storage | null {
  try {
    return window.sessionStorage;
  } catch {
    return null;
  }
}

/** 取服务器上的版本（/version.json，Nginx 不缓存，请求也带 no-store） */
export async function serverBuild(fetcher: typeof fetch = fetch): Promise<string | null> {
  try {
    const r = await fetcher('/version.json', { cache: 'no-store', credentials: 'omit' });
    if (!r.ok) return null;
    const j = (await r.json()) as { build?: unknown };
    return typeof j.build === 'string' ? j.build : null;
  } catch {
    return null;
  }
}

/** 版本对照：不一样时先让 SW 检查更新（autoUpdate 的新 SW 会马上接管），再重新加载一次 */
export async function checkVersion(deps: {
  fetcher?: typeof fetch;
  store?: Storage | null;
  reload?: () => void;
  updateSw?: () => Promise<unknown>;
} = {}): Promise<'none' | 'reload'> {
  const store = deps.store === undefined ? storage() : deps.store;
  const server = await serverBuild(deps.fetcher);
  let reloadedFor: string | null = null;
  try {
    reloadedFor = store?.getItem(GUARD_KEY) ?? null;
  } catch {
    reloadedFor = null;
  }
  const d = decide(BUILD_ID, server, reloadedFor);
  if (d === 'reload' && server) {
    try {
      store?.setItem(GUARD_KEY, server);
    } catch {
      // 记不下来（隐私模式）：照样只在这次启动里重新加载一次
    }
    try {
      await deps.updateSw?.();
    } catch {
      // 检查更新失败也照样重新加载（index.html 不缓存，至少拿到新的入口）
    }
    (deps.reload ?? (() => window.location.reload()))();
  }
  return d;
}

/** 回答新 SW 的 TR_PING（见 public/push-sw.js）：我是新版（带构建编号），不用把我换掉 */
export function answerPings(): void {
  if (!('serviceWorker' in navigator)) return;
  navigator.serviceWorker.addEventListener('message', (e: MessageEvent) => {
    const d = e.data as { type?: string } | null;
    if (d && d.type === 'TR_PING' && e.ports && e.ports[0]) e.ports[0].postMessage({ type: 'TR_PONG', build: BUILD_ID });
  });
}

/** 启动时调用一次（main.tsx） */
export function setupStaleClientGuard(): void {
  answerPings();
  let reg: ServiceWorkerRegistration | undefined;
  registerSW({
    immediate: true,
    onNeedReload() {
      if (reloadOnActivate(window.location.pathname)) window.location.reload();
    },
    onRegisteredSW(_url, r) {
      reg = r;
      document.addEventListener('visibilitychange', () => {
        if (document.visibilityState === 'visible') r?.update().catch(() => undefined);
      });
    },
  });
  void checkVersion({ updateSw: async () => reg?.update() });
}
