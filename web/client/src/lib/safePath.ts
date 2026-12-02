/**
 * 站内跳转的路径（12/02 react-router 7 升级时加，防开放重定向）：只认以一个 "/" 开头的站内路径；
 * "//evil.com"、"/\evil.com"、"https://…"、带控制字符的一律换成 fallback。
 * 用在登录后回到原来的页面（location.state.from）、一次性链接的 next 这类不是写死在代码里的路径。
 */
export function safeInternalPath(p: unknown, fallback = '/'): string {
  if (typeof p !== 'string' || p === '') return fallback;
  if (!p.startsWith('/') || p.startsWith('//') || p.startsWith('/\\')) return fallback;
  // eslint-disable-next-line no-control-regex
  if (/[\u0000-\u001f\u007f\\]/.test(p)) return fallback;
  return p;
}
