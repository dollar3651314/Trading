/**
 * 外汇限额（12/02 Amos 选 2A）：外汇品种（类别 fx）单笔名义价值上限、一个客户外汇持仓 + 挂单合计上限（USD），后端 /api/trading/account 的 fx 给出。
 * 下单面板提前显示：按手数时手数范围和"外汇单笔最多 X USD（约 N 手）"，超了在手数下面一条红字；按金额时金额最多填的数按它算。
 * 后端照样检查（FX_ORDER_LIMIT / FX_USER_LIMIT），这里只是提前告诉客户。原型（mock）默认没有外汇限额。
 */
import type { FxLimits, SymbolInfo } from '../api/types';

export interface FxCaps {
  /** 单笔上限（USD） */
  orderUsd: number;
  /** 外汇持仓合计上限（USD） */
  userUsd: number;
  /** 合计还能下多少（USD，不小于 0） */
  roomUsd: number;
}

/** 不是外汇品种、或者账户接口没给限额时为空 */
export function fxCaps(symbol: Pick<SymbolInfo, 'category'>, fx: FxLimits | null | undefined): FxCaps | null {
  if (symbol.category !== 'fx' || !fx) return null;
  const orderUsd = Number(fx.maxOrderUsd);
  const userUsd = Number(fx.maxUserUsd);
  if (!Number.isFinite(orderUsd) || !Number.isFinite(userUsd)) return null;
  return { orderUsd, userUsd, roomUsd: Math.max(0, Math.floor((userUsd - Number(fx.usedUsd)) * 100) / 100) };
}

/** 这一笔最多多少 USD（单笔上限和合计还能下的较小者），以及是哪一个限制的 */
export function fxMaxUsd(c: FxCaps): { usd: number; by: 'order' | 'user' } {
  return c.roomUsd < c.orderUsd ? { usd: c.roomUsd, by: 'user' } : { usd: c.orderUsd, by: 'order' };
}

/** 按当前价格最多能下几手（按步长向下取整）；perLotUsd = 1 手的名义价值（USD） */
export function fxMaxLots(c: FxCaps, perLotUsd: number, lotStep: string): number {
  const step = Number(lotStep);
  if (!(perLotUsd > 0) || !(step > 0)) return 0;
  return Math.floor(fxMaxUsd(c).usd / (perLotUsd * step) + 1e-9) * step;
}

/** 名义价值（USD）超过哪个限额；没超为空。超单笔优先 */
export function fxProblem(c: FxCaps, notionalUsd: number): 'order' | 'user' | null {
  if (notionalUsd > c.orderUsd + 1e-9) return 'order';
  if (notionalUsd > c.roomUsd + 1e-9) return 'user';
  return null;
}
