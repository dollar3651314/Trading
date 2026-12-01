-- 12/01 生产：Amos 在 Mac · Safari 上每次从机器人打开网页都收到"新设备打开了网页"——设备 Cookie 没有被认出来
-- （浏览器没存下或没带上，原因见 PR；会话 Cookie 也没带上，所以"带着自己旧会话 Cookie 不提醒"也没起作用）。
-- 退一步的识别：设备 Cookie 认不出时，同一个客户最近 30 天见过"同样的系统 · 浏览器 + 同一段 IP（和提醒里显示的一样，IPv4 前 3 段）"的设备，
-- 就当作见过、不提醒（照样记下这次的设备 Cookie）。清空已知设备（安全事件、退出所有网页会话、冻结）后这条也不起作用（记录都删了）
ALTER TABLE account_known_device
  ADD COLUMN ip_prefix VARCHAR(64) NULL COMMENT '第一次见到时的 IP 段（和提醒里显示的一样打码；V52 之前的设备是之后第一次见到时的）' AFTER label,
  ADD KEY idx_account_known_device_similar (user_id, label, ip_prefix);
