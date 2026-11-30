-- 12/01 PR #63 复审：质量守卫"报价一直被判成异常"（情况 (b)）时不自动重新起算基准，要管理员确认。
-- 服务器命令 sudo trading quote-rebase <品种> "原因" 在这里写一条请求（同时在交易库 admin_audit_log 写审计），
-- 报价服务每 3 秒处理一次（pipeline.GuardRebaseRequests），结果写回 result：REBASED 已重新起算 / NOT_HELD 这个品种没有在等确认 / NOT_FOUND 没有这个品种
CREATE TABLE quote_guard_rebase_request (
  id           BIGINT       NOT NULL AUTO_INCREMENT,
  symbol       VARCHAR(16)  NOT NULL,
  requested_by VARCHAR(64)  NOT NULL COMMENT '例如 server:用户名',
  reason       VARCHAR(500) NOT NULL,
  created_at   DATETIME(3)  NOT NULL,
  processed_at DATETIME(3)  NULL,
  result       VARCHAR(16)  NULL,
  PRIMARY KEY (id),
  KEY idx_quote_guard_rebase_pending (processed_at, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='质量守卫重新起算基准的管理员确认请求';
