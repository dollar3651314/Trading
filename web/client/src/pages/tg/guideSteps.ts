/**
 * 方案 B 引导页"把 Telegram 改成在 Telegram 里打开链接"的步骤——菜单路径集中在这一个文件里，Amos 确认真机截图后只改这里。
 * 每一步一行：动作（按界面语言显示中文或英文）+ 菜单名（中文和英文都写，Telegram 按用户的语言显示其中一种）。
 * **中文菜单路径已证实**（Amos 2026-11-28 真机照着找到了开关：iOS 设置 → 数据与存储 → 在应用内打开链接；安卓（华为）设置 → 聊天设置 → 应用内浏览器）。
 * 英文菜单名是对应的英文界面名称，还没有真机核对（未验证）。APPROXIMATE = true 时页面上会加一句"菜单名称以你的 Telegram 为准"。
 */
import type { PlatformFamily } from '../../lib/telegramInApp';

/** 菜单路径还没经真机确认时设成 true（中文路径 2026-11-28 已由 Amos 真机证实） */
export const APPROXIMATE = false;

export interface GuideStep {
  /** 动作（中文 / 英文界面） */
  actionZh: string;
  actionEn: string;
  /** 要点的菜单名（中文、英文都显示） */
  menuZh: string;
  menuEn: string;
  /** 菜单名后面的补充（可空） */
  afterZh?: string;
  afterEn?: string;
}

export const GUIDE_STEPS: Record<Exclude<PlatformFamily, 'OTHER'>, GuideStep[]> = {
  IOS: [
    { actionZh: '打开 Telegram，点右下角', actionEn: 'Open Telegram, tap at the bottom right', menuZh: '设置', menuEn: 'Settings' },
    { actionZh: '进入', actionEn: 'Go to', menuZh: '数据与存储', menuEn: 'Data and Storage' },
    { actionZh: '把', actionEn: 'Turn on', menuZh: '在应用内打开链接', menuEn: 'Open Links in App / In-App Browser', afterZh: '的开关打开', afterEn: '' },
  ],
  ANDROID: [
    { actionZh: '打开 Telegram，点左上角 ☰ 再点', actionEn: 'Open Telegram, tap ☰ at the top left, then', menuZh: '设置', menuEn: 'Settings' },
    { actionZh: '进入', actionEn: 'Go to', menuZh: '聊天设置', menuEn: 'Chat Settings' },
    { actionZh: '把', actionEn: 'Turn on', menuZh: '应用内浏览器', menuEn: 'In-App Browser', afterZh: '的开关打开', afterEn: '' },
  ],
};
