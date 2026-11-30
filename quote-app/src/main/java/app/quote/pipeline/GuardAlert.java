package app.quote.pipeline;

import app.quote.health.AlertCheck;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 11/30 PR #63 复审：质量守卫的告警（经心跳到 trading-app，状态一变就发告警邮件）。没有真实报价源（报价模式 none，或只有模拟价）时没有这两项。
 * <ul>
 *   <li>11/30 起每个品种单独一项，名字后面加 {@code .<品种>}（见 {@link #evaluate}）；</li>
 *   <li>{@code quote.guard-hold}：这个品种报价一直被判成异常、超过 rebase-after 了，保持不能交易，等备源 / 参考价认同或管理员确认；</li>
 *   <li>{@code quote.guard-rebase}：最近 1 小时内有品种重新起算过基准（休市后跳空、备源认同、管理员确认）；</li>
 *   <li>{@code quote.guard-confirm-mismatch}：最近 1 小时内管理员确认了某个价格，但下一条报价对不上，没有重新起算（11/30 修正）；</li>
 *   <li>{@code quote.not-fresh}：开市、一直收到报价，但超过 5 分钟没有一条正常，又不在等确认里（点差、时间戳、买卖倒挂一类的拒绝，11/30 新增）。</li>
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

  /**
   * 11/30 测试环境的教训：以前三项都是"一项列出所有品种"。邮件按项的状态变化发（trading-app 的 AlertMonitor）：这一项已经是异常时，
   * 再有品种加进来只改了说明文字、不会再发邮件；一部分品种恢复、还有别的没恢复时，也不发恢复邮件。
   * 测试环境 05:45 的告警只列了当时在等确认的 6 个外汇对；另外 8 个后来才进等确认（推断），只改了说明、没有邮件，一直卡着没人知道。
   * 现在每个品种单独一项（{@code quote.guard-hold.<品种>} 等）：每个品种进入、恢复都各自发邮件；出现过的品种一直留着（正常时 ok=true），
   * 这样恢复时 AlertMonitor 能发恢复邮件（一项不再出现时它只清状态、不发恢复）。
   */
  private final java.util.Set<String> listedHold = java.util.concurrent.ConcurrentHashMap.newKeySet();
  private final java.util.Set<String> listedRebase = java.util.concurrent.ConcurrentHashMap.newKeySet();
  private final java.util.Set<String> listedMismatch = java.util.concurrent.ConcurrentHashMap.newKeySet();
  private final java.util.Set<String> listedNotFresh = java.util.concurrent.ConcurrentHashMap.newKeySet();

  /** 一直收到报价、但超过这么久没有一条是正常的（FRESH），又不在"等确认"里：单独告警（点差、时间戳、买卖倒挂一类的拒绝不会进等确认） */
  static final Duration NOT_FRESH_ALERT_AFTER = Duration.ofMinutes(5);

  @Override
  public List<Item> evaluate() {
    List<Item> out = new ArrayList<>();
    if (!enabled.getAsBoolean()) return out; // 没有真实报价源（只有模拟价）：不需要检查
    Instant now = clock.instant();
    Map<String, BigDecimal> held = processor.guardHeld();
    listedHold.addAll(held.keySet());
    for (String sym : new java.util.TreeSet<>(listedHold)) {
      BigDecimal mid = held.get(sym);
      boolean ok = !held.containsKey(sym);
      out.add(new Item("quote.guard-hold." + sym, "报价一直异常、等确认：" + sym, "Quote held: " + sym, ok, ok ? "正常"
          : sym + " 的报价一直被判成异常（最新被拒的价格 " + (mid == null ? "?" : mid.toPlainString()) + "），已暂停（不能交易）。核对这个价格是真的以后，"
              + "在服务器执行 sudo trading quote-rebase " + sym + " \"原因\"（确认的就是这个价格：下一条报价要接近它才生效）；备源或参考价认同新价位时会自动恢复"));
    }
    Map<String, List<String>> rebases = new java.util.TreeMap<>();
    for (QualityGuard.Rebase x : processor.guardRebases(now.minus(REBASE_ALERT_FOR))) {
      rebases.computeIfAbsent(x.symbol(), k -> new ArrayList<>()).add(how(x.how()) + "（" + (x.from() == null ? "?" : x.from().toPlainString()) + " → "
          + (x.to() == null ? "下一条报价" : x.to().toPlainString()) + (x.by() == null ? "" : "，" + x.by()) + "，" + x.at() + "）");
    }
    listedRebase.addAll(rebases.keySet());
    for (String sym : new java.util.TreeSet<>(listedRebase)) {
      List<String> r = rebases.get(sym);
      out.add(new Item("quote.guard-rebase." + sym, "报价基准重新起算：" + sym, "Quote guard rebased: " + sym, r == null,
          r == null ? "正常" : sym + " 最近 1 小时内重新起算过基准：" + String.join("；", r)));
    }
    Map<String, List<String>> mismatches = new java.util.TreeMap<>();
    for (QualityGuard.Rebase x : processor.guardConfirmMismatches(now.minus(REBASE_ALERT_FOR))) {
      mismatches.computeIfAbsent(x.symbol(), k -> new ArrayList<>())
          .add("确认的价格 " + x.from().toPlainString() + "，下一条报价 " + x.to().toPlainString() + (x.by() == null ? "" : "，" + x.by()) + "，" + x.at());
    }
    listedMismatch.addAll(mismatches.keySet());
    for (String sym : new java.util.TreeSet<>(listedMismatch)) {
      List<String> m = mismatches.get(sym);
      out.add(new Item("quote.guard-confirm-mismatch." + sym, "确认的价格对不上：" + sym, "Quote guard confirmation mismatch: " + sym, m == null,
          m == null ? "正常" : sym + " 最近 1 小时内管理员确认了新价位，但下一条报价对不上，没有重新起算，继续等确认：" + String.join("；", m)));
    }
    Map<String, String> notFresh = processor.notFresh(now, NOT_FRESH_ALERT_AFTER);
    held.keySet().forEach(notFresh::remove); // 在等确认里的已经单独告警
    listedNotFresh.addAll(notFresh.keySet());
    for (String sym : new java.util.TreeSet<>(listedNotFresh)) {
      String st = notFresh.get(sym);
      out.add(new Item("quote.not-fresh." + sym, "一直收到报价但没有正常报价：" + sym, "Quotes arriving but none fresh: " + sym, st == null,
          st == null ? "正常" : sym + " 超过 " + NOT_FRESH_ALERT_AFTER.toMinutes() + " 分钟一直收到报价，但没有一条正常（最近的状态 " + st
              + "，例如点差太大、时间戳差太多、买卖倒挂），这个品种一直不能交易"));
    }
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
