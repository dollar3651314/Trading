-- 11/30 PR #73 审查：监控告警一轮检查里有多个变化（例如报价服务按品种的告警切换报价源时二三十项一起变异常、确认后一起恢复）时合并成一封汇总邮件。
-- 发给告警邮箱（FX_ALERT_EMAILS），按邮箱发、中英文各一份；{titleZh}/{titleEn} 是写好的标题（"告警：报价一直异常、等确认 8 个（新增 8）"），
-- {bodyZh}/{bodyEn} 列出新增异常、已恢复、仍然异常的项，{at} 是 UTC 时间
INSERT INTO notify_template (code, audience, kind, name_zh, name_en, title_zh, title_en, body_zh, body_en, variables, channels) VALUES
('OPS_ALERT_DIGEST', 'STAFF', NULL, '监控告警汇总', 'Monitoring alert digest',
  '{titleZh}', '{titleEn}',
  '{bodyZh}\n检查时间（UTC）：{at}\n每一项 30 分钟内不重复提醒；恢复时会再发邮件。当前状态见健康检查 /api/health 的 alerts。',
  '{bodyEn}\nChecked at (UTC): {at}\nEach item is not repeated within 30 minutes; recoveries are mailed too. Current state: alerts in /api/health.',
  'titleZh,titleEn,bodyZh,bodyEn,at', 'EMAIL');
