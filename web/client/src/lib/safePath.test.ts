/** 12/02 react-router 7 升级：登录后回到原来页面、一次性链接的 next 只认站内路径（防开放重定向） */
import { describe, expect, it } from 'vitest';
import { safeInternalPath } from './safePath';

describe('safeInternalPath', () => {
  it('站内路径原样返回（带查询参数也可以）', () => {
    expect(safeInternalPath('/trade/XAUUSD')).toBe('/trade/XAUUSD');
    expect(safeInternalPath('/funds?tab=withdraw')).toBe('/funds?tab=withdraw');
    expect(safeInternalPath('/')).toBe('/');
  });

  it('外站、协议相对、反斜杠、控制字符、不是字符串 → fallback', () => {
    for (const p of ['//evil.com', '//evil.com/x', '/\\evil.com', '/\\\\evil.com', 'https://evil.com', 'javascript:alert(1)', 'evil.com', '/a\tb', '/a\nb', '/a\\b', '']) {
      expect(safeInternalPath(p)).toBe('/');
    }
    expect(safeInternalPath(undefined, '/home')).toBe('/home');
    expect(safeInternalPath(42)).toBe('/');
  });
});
