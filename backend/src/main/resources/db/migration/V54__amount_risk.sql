-- 12/01 Amos 批"按金额"（技术方案 amount-mode/tech-plan.md 第 5、7、9 节，"全部按建议"）：后台风控，客户看不到
-- ① 穿仓金额 shortfall：平仓时亏损超过保证金、被封顶的部分（平台承担）。按金额没有维持保证金，任何越过强平价的成交都会穿仓
ALTER TABLE trading_position
  ADD COLUMN shortfall DECIMAL(24,8) NULL COMMENT '穿仓金额（USD，正数）：平仓亏损超过保证金被封顶的部分，平台承担；没有穿仓为空' AFTER realized_pnl,
  ADD KEY idx_trading_position_closed (closed_at),
  ADD KEY idx_trading_position_symbol_closed (symbol, closed_at, shortfall),
  ADD KEY idx_trading_position_mode_symbol_opened (order_mode, symbol, opened_at);

-- ② 下单 IP：对敲配对（同一 IP 段、同品种、反向、短时间内开按金额仓位）用；以前的订单为空
ALTER TABLE trading_order
  ADD COLUMN client_ip VARCHAR(45) NULL COMMENT '下单时的客户端 IP（Nginx 传来的真实 IP）；风控配对用，不给客户看' AFTER client_order_id;

-- ③ 风控页设置（不在系统配置页）：
--    risk.shortfallAlertUsd        当日穿仓合计达到它时给风控邮箱发一封邮件；0 = 不发
--    risk.amountAutoPause          当日某品种穿仓合计达到 risk.amountPauseShortfallUsd 时自动拒绝这个品种的按金额开仓（客户看到"品种暂停开仓"）；默认关
--    risk.amountPauseShortfallUsd  上面开关的阈值；0 = 不暂停
--    risk.pairWindowMinutes        对敲配对的时间窗口（两笔开仓相隔不超过几分钟，1～60）
--    risk.shortfallAlertedDay      已经发过穿仓告警的日期（UTC，系统自己写；应用重启后当天不重发）
INSERT INTO common_config (config_key, value) VALUES
  ('risk.shortfallAlertUsd', '1000'),
  ('risk.amountAutoPause', 'false'),
  ('risk.amountPauseShortfallUsd', '5000'),
  ('risk.pairWindowMinutes', '10'),
  ('risk.shortfallAlertedDay', '');

-- ④ 穿仓告警邮件（发给风控邮箱 FX_RISK_ALERT_EMAILS）
INSERT INTO notify_template (code, audience, kind, name_zh, name_en, title_zh, title_en, body_zh, body_en, variables, channels) VALUES
('RISK_SHORTFALL', 'STAFF', NULL, '风控：穿仓金额超过阈值', 'Risk: shortfall over threshold',
  '风控：今日穿仓 {total} USD', 'Risk: shortfall today {total} USD',
  '今日（UTC）穿仓合计 {total} USD，达到告警阈值 {threshold} USD。\n最近一笔：{symbol} 持仓 {positionNo}，穿仓 {amount} USD。\n请在后台风控页查看按品种、按客户的明细。',
  'Total shortfall today (UTC) is {total} USD, reaching the alert threshold of {threshold} USD.\nLatest: {symbol} position {positionNo}, shortfall {amount} USD.\nSee the risk page in the admin console for details by symbol and by customer.',
  'total,threshold,symbol,positionNo,amount', 'EMAIL');
