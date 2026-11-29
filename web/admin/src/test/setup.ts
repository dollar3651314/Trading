import '@testing-library/jest-dom/vitest';
import { configure } from '@testing-library/react';
import { setLatency } from '../mocks/runtime';

// jsdom 没有 matchMedia（Ant Design 的响应式依赖它）
if (!window.matchMedia) {
  window.matchMedia = (query: string) =>
    ({
      matches: query.includes('min-width') ? true : false,
      media: query,
      onchange: null,
      addListener: () => undefined,
      removeListener: () => undefined,
      addEventListener: () => undefined,
      removeEventListener: () => undefined,
      dispatchEvent: () => false,
    }) as MediaQueryList;
}
// findBy / waitFor 默认只等 1 秒：机器忙（例如后端测试同时在跑）时 antd 页面渲染偶尔超过 1 秒，"出金审核页（M6）拒绝时必须填写原因"
// 因此偶发失败（#55）。等待上限放宽到 3 秒只是多等一会儿，断言内容不变，元素早出现照样立刻通过；不是放宽测试
configure({ asyncUtilTimeout: 3000 });
// 测试里去掉模拟延迟
setLatency({ min: 0, max: 0, slow: 0 });
const origGCS = window.getComputedStyle;
window.getComputedStyle = (elt: Element) => origGCS(elt);
