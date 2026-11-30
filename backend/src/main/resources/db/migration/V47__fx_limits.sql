-- 11/30 Amos 批准外汇接 biquote（免费、没有 SLA、价格是参考价）时的安全措施第 3 条：外汇品种先用很低的限额，系统配置页可以改。
--   risk.fx.maxOrderUsd：外汇品种单笔名义价值上限（USD，含限价挂单、改单）；默认 2,000（EURUSD 0.01 手约 1,160 USD）
--   risk.fx.maxUserUsd：一个客户外汇品种的持仓 + 挂单名义价值合计上限（USD）；默认 10,000
-- 超过时拒绝下单（POSITION_LIMIT，和"超过持仓上限"同一个错误码，客户端不用改）。原来的单客户总持仓上限照旧另算。
-- 外汇品种开不开放仍由 Amos 在后台品种页决定，这里不改品种的开关。
-- 可以重跑：INSERT IGNORE，已经有这两行（例如后台改过）就不动。失败后重跑之前要先 `flyway repair`（同 V45、V46 的说明）。
INSERT IGNORE INTO common_config (config_key, value) VALUES ('risk.fx.maxOrderUsd', '2000'), ('risk.fx.maxUserUsd', '10000');
