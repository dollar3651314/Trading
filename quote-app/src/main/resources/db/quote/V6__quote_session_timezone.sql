-- 11/30（交易端迁移 V48）：品种的交易时段、休市日按哪个时区解释（IANA 名，默认 UTC）。值由交易端同步过来（PUT /internal/catalog 的 sessionTz）
ALTER TABLE quote_symbol ADD COLUMN session_tz VARCHAR(40) NOT NULL DEFAULT 'UTC' COMMENT '交易时段、休市日按哪个时区解释' AFTER category;
