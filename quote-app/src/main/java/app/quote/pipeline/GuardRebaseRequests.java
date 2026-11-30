package app.quote.pipeline;

import app.quote.catalog.SymbolCatalog;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 12/01 PR #63 复审：管理员确认重新起算质量守卫的基准。服务器命令 {@code sudo trading quote-rebase <品种> "原因"} 在报价库
 * {@code quote_guard_rebase_request} 写请求（审计写在交易库的 admin_audit_log），这里每 3 秒处理一次，结果写回：
 * CONFIRMED（已接受确认：下一条报价在阈值内接近告警里显示的价格才当新基准，对不上继续等确认、再告警）/ NOT_HELD（这个品种没有在等确认，没有改）/
 * NOT_FOUND（没有这个品种）。12/01 修正前叫 REBASED（V5 迁移注释里的写法，已发布的迁移不能改）。
 * 重新起算会出现在告警项 {@code quote.guard-rebase}（告警邮件）。
 */
@Component
class GuardRebaseRequests {

  private static final Logger log = LoggerFactory.getLogger(GuardRebaseRequests.class);

  private final JdbcTemplate jdbc;
  private final QuoteProcessor processor;
  private final SymbolCatalog catalog;
  private final Clock clock;

  GuardRebaseRequests(JdbcTemplate jdbc, QuoteProcessor processor, SymbolCatalog catalog, Clock clock) {
    this.jdbc = jdbc;
    this.processor = processor;
    this.catalog = catalog;
    this.clock = clock;
  }

  @Scheduled(fixedDelay = 3000, initialDelay = 3000)
  void poll() {
    List<Map<String, Object>> rows;
    try {
      rows = jdbc.queryForList("SELECT id, symbol, requested_by FROM quote_guard_rebase_request WHERE processed_at IS NULL ORDER BY id LIMIT 20");
    } catch (RuntimeException e) {
      log.warn("读取重新起算请求失败：{}", e.getMessage());
      return;
    }
    for (Map<String, Object> r : rows) handle(((Number) r.get("id")).longValue(), String.valueOf(r.get("symbol")), String.valueOf(r.get("requested_by")));
  }

  void handle(long id, String symbol, String by) {
    String result;
    if (catalog.get(symbol).isEmpty()) result = "NOT_FOUND";
    else result = processor.confirmGuardRebase(symbol, by) ? "CONFIRMED" : "NOT_HELD";
    jdbc.update("UPDATE quote_guard_rebase_request SET processed_at = ?, result = ? WHERE id = ? AND processed_at IS NULL",
        LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), result, id);
    log.warn("重新起算基准的请求 #{}（{}，{}）：{}", id, symbol, by, result);
  }
}
