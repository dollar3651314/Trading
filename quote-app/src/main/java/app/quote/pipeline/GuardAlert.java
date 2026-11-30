package app.quote.pipeline;

import app.quote.health.AlertCheck;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 11/30 PR #63 复审：质量守卫的告警（经心跳到 trading-app，状态一变就发告警邮件）。没有真实报价源（报价模式 none，或只有模拟价）时没有这两项。
 * <ul>
 *   <li>{@code quote.guard-hold}：有品种报价一直被判成异常、超过 rebase-after 了，保持不能交易，等备源 / 参考价认同或管理员确认；</li>
 *   <li>{@code quote.guard-rebase}：最近 1 小时内有品种重新起算过基准（休市后跳空、备源认同、管理员确认）；</li>
 *   <li>{@code quote.guard-confirm-mismatch}：最近 1 小时内管理员确认了某个价格，但下一条报价对不上，没有重新起算（11/30 修正）。</li>
 * </ul>
 */
@Component
class GuardAlert implements AlertCheck {

  static final Duration REBASE_ALERT_FOR = Duration.ofHours(1);

  private final QuoteProcessor processor;
  private final Clock clock;
  private final java.util.function.BooleanSupplier enabled;

  @org.springframework.beans.factory.annotation.Autowired
  GuardAlert(QuoteProcessor processor, Clock clock, org.springframework.beans.factory.ObjectProvider<app.quote.feed.QuoteRouter> router) {
    this.processor = processor;
    this.clock = clock;
    this.enabled = () -> {
      app.quote.feed.QuoteRouter r = router.getIfAvailable();
      return r != null && !r.subscriptions().isEmpty();
    };
  }

  /** 测试用：没有真实报价源时也给出告警项 */
  GuardAlert(QuoteProcessor processor, Clock clock) {
    this.processor = processor;
    this.clock = clock;
    this.enabled = () -> true;
  }

  @Override
  public List<Item> evaluate() {
    List<Item> out = new ArrayList<>();
    if (!enabled.getAsBoolean()) return out; // 没有真实报价源（只有模拟价）：不需要检查
    Map<String, BigDecimal> held = processor.guardHeld();
    List<String> h = new ArrayList<>();
    held.forEach((sym, mid) -> h.add(sym + "（最新被拒的价格 " + (mid == null ? "?" : mid.toPlainString()) + "）"));
    out.add(new Item("quote.guard-hold", "报价一直异常、等确认", "Quote held: all quotes rejected as anomalous", h.isEmpty(), h.isEmpty() ? "正常"
        : h.size() + " 个品种报价一直被判成异常，已暂停（不能交易）：" + String.join("、", h)
            + "。核对上面这个价格是真的以后，在服务器执行 sudo trading quote-rebase <品种> \"原因\"（确认的就是这个价格：下一条报价要接近它才生效）；"
            + "备源或参考价认同新价位时会自动恢复"));
    List<String> r = new ArrayList<>();
    for (QualityGuard.Rebase x : processor.guardRebases(clock.instant().minus(REBASE_ALERT_FOR))) {
      r.add(x.symbol() + " " + how(x.how()) + "（" + (x.from() == null ? "?" : x.from().toPlainString()) + " → " + (x.to() == null ? "下一条报价" : x.to().toPlainString())
          + (x.by() == null ? "" : "，" + x.by()) + "，" + x.at() + "）");
    }
    out.add(new Item("quote.guard-rebase", "报价基准重新起算", "Quote guard rebased", r.isEmpty(),
        r.isEmpty() ? "正常" : "最近 1 小时内重新起算过基准：" + String.join("；", r)));
    List<String> m = new ArrayList<>();
    for (QualityGuard.Rebase x : processor.guardConfirmMismatches(clock.instant().minus(REBASE_ALERT_FOR))) {
      m.add(x.symbol() + "（确认的价格 " + x.from().toPlainString() + "，下一条报价 " + x.to().toPlainString() + (x.by() == null ? "" : "，" + x.by()) + "，" + x.at() + "）");
    }
    out.add(new Item("quote.guard-confirm-mismatch", "确认的价格对不上", "Quote guard confirmation mismatch", m.isEmpty(),
        m.isEmpty() ? "正常" : "最近 1 小时内管理员确认了新价位，但下一条报价对不上，没有重新起算，继续等确认：" + String.join("；", m)));
    return out;
  }

  private static String how(String how) {
    return switch (how) {
      case "gap" -> "休市或断线后跳空";
      case "confirmed" -> "备源或参考价认同新价位";
      case "admin" -> "管理员确认";
      default -> how;
    };
  }
}
