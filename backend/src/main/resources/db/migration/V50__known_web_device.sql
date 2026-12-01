-- 12/01 Amos 选 A + D：客户可以在 Telegram 以外的浏览器里用网页以后，加"新设备提醒"（A）。
-- ① 客户用过的浏览器：浏览器里存一个随机的设备 Cookie（fx_device，HttpOnly，400 天），库里只存它的 SHA-256。
--    从机器人进网页、新建会话时，这个客户没见过这个设备就在机器人里提醒一次；见过的不再提醒（Amos 不要每次都发）
CREATE TABLE account_known_device (
  user_id       BIGINT      NOT NULL,
  device_hash   CHAR(64)    NOT NULL COMMENT '设备 Cookie 的 SHA-256（原值只在客户的浏览器里）',
  label         VARCHAR(64) NOT NULL COMMENT '第一次见到时的设备大致信息（系统 · 浏览器）',
  first_seen_at DATETIME(3) NOT NULL,
  last_seen_at  DATETIME(3) NOT NULL,
  PRIMARY KEY (user_id, device_hash)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='客户用过的网页设备（新设备提醒）';

-- ② 提醒文案：沿用 V36 的 LOGIN_NEW_DEVICE（只发 Telegram，按钮在 NotifyWorker.actions），改成"第一次在这台设备上打开"，不带任何内部编号（C162）
UPDATE notify_template SET
  name_zh = '新设备第一次打开网页（安全提醒）',
  name_en = 'Web opened on a new device (security alert)',
  title_zh = '新设备打开了网页',
  title_en = 'Web opened on a new device',
  body_zh = '你的账户第一次在这台设备上打开了网页：{device}，IP {ip}，时间（UTC）{at}。以后在这台设备上打开不会再提醒。\n如果不是你本人，请马上点下面的「不是我，冻结提现」，再点「退出所有网页会话」。',
  body_en = 'Your account was opened on the web from a new device: {device}, IP {ip}, at {at} (UTC). You will not be notified again for this device.\nIf this was not you, tap "不是我，冻结提现" (Not me, freeze withdrawals) below right away, then "退出所有网页会话" (Sign out all web sessions).',
  variables = 'device,ip,at'
WHERE code = 'LOGIN_NEW_DEVICE';
