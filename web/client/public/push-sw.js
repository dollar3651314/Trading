/*
 * Web Push（S17，通知方案第 8 节）。由 Workbox 生成的 Service Worker 通过 importScripts 加载（vite.config.ts）。
 * 推送内容是后端 NotifyWorker.pushPayload 生成的 JSON：{title, body, kind, id}。
 * - 页面正开着并在前台时不再弹系统通知（页面会收到 WebSocket 推送并显示提示），避免重复；
 * - 点击通知打开（或切到）站内信页面。
 */
self.addEventListener('push', (event) => {
  let data = {};
  try {
    data = event.data ? event.data.json() : {};
  } catch (e) {
    data = { body: event.data ? event.data.text() : '' };
  }
  const title = data.title || 'Trading';
  event.waitUntil(
    self.clients.matchAll({ type: 'window', includeUncontrolled: true }).then((list) => {
      const visible = list.some((c) => c.visibilityState === 'visible' && c.focused);
      if (visible) return undefined;
      return self.registration.showNotification(title, {
        body: data.body || '',
        icon: '/icon-192.png',
        badge: '/icon-192.png',
        tag: data.id ? `fx-${data.id}` : undefined,
        data: { url: '/me/notifications' },
      });
    }),
  );
});

self.addEventListener('notificationclick', (event) => {
  event.notification.close();
  const url = (event.notification.data && event.notification.data.url) || '/me/notifications';
  event.waitUntil(
    self.clients.matchAll({ type: 'window', includeUncontrolled: true }).then((list) => {
      for (const c of list) {
        if ('focus' in c) {
          if ('navigate' in c) c.navigate(url).catch(() => undefined);
          return c.focus();
        }
      }
      return self.clients.openWindow ? self.clients.openWindow(url) : undefined;
    }),
  );
});

/*
 * 12/01 旧版网页保护（生产：Mac Safari 里装着旧版本的 Service Worker，点机器人按钮打开 /tg-link 看到旧版的邮箱登录页）。
 * 浏览器在导航时会检查 sw.js（绕过 HTTP 缓存，Nginx 也不缓存它），有变化就装上新的 SW；新 SW skipWaiting + clientsClaim 马上接管，
 * 但<b>已经打开的页面还是旧 SW 给的旧版本</b>，旧版本的代码里没有"换新"的逻辑。所以由新 SW 在激活时问每个页面"你是新版吗"（TR_PING）：
 * 新版页面（src/lib/staleClient.ts answerPings）回 TR_PONG；2 秒内没回答的是旧版页面，导航到它当前的地址（这时由新 SW 处理：
 * /tg、/tg-link、/tg-check 不走缓存直接向服务器要，其余用新的缓存），换成新版。每次激活只做一次，不会循环。
 */
self.addEventListener('activate', (event) => {
  event.waitUntil(self.trReplaceLegacyPages(2000));
});

/** 新版页面回答了 TR_PONG → true；超时、发不出去 → false（发不出去按"不用换"处理） */
self.trPing = (client, ms) =>
  new Promise((resolve) => {
    let done = false;
    const finish = (v) => {
      if (done) return;
      done = true;
      resolve(v);
    };
    const ch = new MessageChannel();
    const timer = setTimeout(() => finish(false), ms);
    ch.port1.onmessage = (e) => {
      if (e.data && e.data.type === 'TR_PONG') {
        clearTimeout(timer);
        finish(true);
      }
    };
    try {
      client.postMessage({ type: 'TR_PING' }, [ch.port2]);
    } catch (e) {
      clearTimeout(timer);
      finish(true);
    }
  });

self.trReplaceLegacyPages = (ms) =>
  self.clients
    .claim()
    .then(() => self.clients.matchAll({ type: 'window', includeUncontrolled: true }))
    .then((list) =>
      Promise.all(
        list.map((c) =>
          self.trPing(c, ms).then((fresh) => (fresh || typeof c.navigate !== 'function' ? undefined : c.navigate(c.url).catch(() => undefined))),
        ),
      ),
    )
    .catch(() => undefined);
