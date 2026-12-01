-- 12/01 Amos 批"按金额"下单（技术方案 amount-mode/tech-plan.md，"全部按建议"）：
-- ① 订单、持仓记下单方式 order_mode：LOTS 按手数（以前的全部数据）/ AMOUNT 按金额（客户填本金 + 金额，系统算手数和倍数）
-- ② 杠杆（倍数）改成两位小数：按金额的倍数 = 名义价值 ÷ 本金，不是整数。INT → DECIMAL 不丢数据，按手数的仍是整数
-- ③ 订单记客户填的本金 margin_amount（只有按金额有；持仓的保证金就是它）
ALTER TABLE trading_order
  MODIFY leverage DECIMAL(12,2) NOT NULL,
  ADD COLUMN order_mode VARCHAR(8) NOT NULL DEFAULT 'LOTS' COMMENT 'LOTS 按手数 / AMOUNT 按金额' AFTER order_type,
  ADD COLUMN margin_amount DECIMAL(24,8) NULL COMMENT '按金额：客户填的本金（= 持仓的保证金）；按手数为空' AFTER leverage;
ALTER TABLE trading_position
  MODIFY leverage DECIMAL(12,2) NOT NULL,
  ADD COLUMN order_mode VARCHAR(8) NOT NULL DEFAULT 'LOTS' COMMENT 'LOTS 按手数 / AMOUNT 按金额（维持保证金率记 0，强平 = 亏光本金）' AFTER side;

-- ④ 默认下单方式：全局（common_config trading.defaultOrderMode，默认按手数）+ 品种单独设置（空 = 跟全局）
ALTER TABLE market_symbol
  ADD COLUMN default_order_mode VARCHAR(8) NULL COMMENT '这个品种客户端默认的下单方式 LOTS / AMOUNT；空 = 跟全局 trading.defaultOrderMode' AFTER open_paused;
INSERT INTO common_config (config_key, value) VALUES ('trading.defaultOrderMode', 'LOTS');

-- ⑤ 黄金：最小手数、步长改成 0.001（0.01 手约 4,200 USDT，本金 100 时按金额最低只能 ×42），默认按金额
UPDATE market_symbol SET min_lots = 0.001, lot_step = 0.001, default_order_mode = 'AMOUNT' WHERE code = 'XAUUSD';
