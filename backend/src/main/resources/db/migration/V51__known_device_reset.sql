-- 12/01 PR #75 跟进：安全事件（换绑、找回完成、改提现密码等）、「退出所有网页会话」和冻结账户时清空客户的已知设备（account_known_device），
-- 之后任何设备再从机器人进网页都会重新提醒一次。这里记下最后一次清空的时间和原因：清空过的客户，
-- "浏览器带着自己以前的会话 Cookie 就不提醒"这条不再适用（攻击者以前登录过的浏览器也带着这个客户的旧会话 Cookie），只认设备 Cookie
CREATE TABLE account_known_device_reset (
  user_id  BIGINT      NOT NULL,
  reset_at DATETIME(3) NOT NULL,
  reason   VARCHAR(16) NOT NULL COMMENT 'SECURITY（安全事件）/ LOGOUT_ALL（退出所有网页会话）/ FREEZE（冻结账户）',
  PRIMARY KEY (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='已知设备最后一次清空（新设备提醒）';
