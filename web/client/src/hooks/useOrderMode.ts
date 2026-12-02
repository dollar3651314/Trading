/**
 * 下单方式（12/01）：按手数 / 按金额。默认按后台设置（品种单独设置优先，否则全局），客户切换后这台设备按品种记住（localStorage fx.orderMode.<品种>）
 */
import { useState } from 'react';
import type { SymbolInfo } from '../api/types';

const MODE_KEY = 'fx.orderMode.';

export function useOrderMode(symbol: SymbolInfo): ['lots' | 'amount', (m: 'lots' | 'amount') => void] {
  const [mode, setMode] = useState<'lots' | 'amount'>(() => {
    try {
      const v = localStorage.getItem(MODE_KEY + symbol.code);
      if (v === 'lots' || v === 'amount') return v;
    } catch {
      /* 读不到本地存储：用后台设置 */
    }
    return symbol.defaultOrderMode === 'amount' ? 'amount' : 'lots';
  });
  const change = (m: 'lots' | 'amount') => {
    setMode(m);
    try {
      localStorage.setItem(MODE_KEY + symbol.code, m);
    } catch {
      /* 记不下：只这一次有效 */
    }
  };
  return [mode, change];
}
