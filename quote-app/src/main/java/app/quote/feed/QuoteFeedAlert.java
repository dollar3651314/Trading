package app.quote.feed;

import app.quote.health.AlertCheck;
import app.quote.catalog.SymbolCatalog;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * 真实报价源的业务告警（E8，内部文档 第 5.2 节）。只进健康检查的 {@code alerts} 和告警邮件，<b>不影响 status</b>（约定 24）。
 * <ul>
 *   <li>{@code quote.alltick} / {@code quote.itick} / {@code quote.binance} / {@code quote.binance-futures}（配了 token、打开了开关才有；
 *       币安永续 11/30「黄金接币安」起单独一项，只看永续连接和黄金、白银）：有连接没连上，或者这家负责的品种有开市的、但超过 {@code silence-alert} 没给任何报价；</li>
 *   <li>{@code quote.failover}（配了两家才有）：有品种正在用备源；</li>
 *   <li>{@code quote.deviation}（配了两家才有）：有品种因为两家价格偏差暂停开仓（平仓照常，用主源价格）；</li>
 *   <li>11/30 {@code quote.biquote}（打开了 biquote 才有，和其他报价源一样）；{@code quote.deviation-switch}（配了两家才有）：有品种偏差过大按策略切到了备源；
 *       {@code quote.stale-pause}（配了 stale-pause-after 才有）：有品种正在用的源过期、暂停开仓；{@code quote.reference}（配了参考价才有）：有品种和参考价偏差过大、暂停开仓。
 *       11/30 {@code quote.deviation-unresolved}：偏差切换期间备源断了，回到主源但暂停开仓。
 *       这些项经心跳到 trading-app，状态一变就发告警邮件（切换、暂停都会发）。</li>
 * </ul>
 * 只看内存里的状态，不访问网络。详情里没有 token（错误信息已经抹掉）。
 */
@Component
class QuoteFeedAlert implements AlertCheck {

  private final QuoteFeeds feeds;
  private final QuoteRouter router;
  private final SymbolCatalog catalog;
  private final QuoteFeedsProperties props;
  private final Clock clock;
  private final Instant startedAt = Instant.now();

  QuoteFeedAlert(QuoteFeeds feeds, QuoteRouter router, SymbolCatalog catalog, QuoteFeedsProperties props, Clock clock) {
    this.feeds = feeds;
    this.router = router;
    this.catalog = catalog;
    this.props = props;
    this.clock = clock;
  }

  @Override
  public List<Item> evaluate() {
    List<Item> out = new ArrayList<>();
    Instant now = clock.instant();
    for (QuoteFeed f : feeds.feeds()) {
      if (f instanceof BinanceFeed b && b.status().stream().anyMatch(c -> BinanceFeed.isFutures(c.channel()))) {
        // 11/30 黄金接币安：永续单独一项 quote.binance-futures（黄金、白银），现货仍是 quote.binance（加密货币）
        if (b.status().stream().anyMatch(c -> !BinanceFeed.isFutures(c.channel()))) {
          out.add(item("quote." + f.name(), "报价源 " + f.name() + " 异常", "Quote feed " + f.name() + " problem",
              b.status().stream().filter(c -> !BinanceFeed.isFutures(c.channel())).toList(), router.symbolsOf(f.name(), BinanceFeed.SPOT), b.lastQuoteAt(false), now));
        }
        out.add(item("quote.binance-futures", "报价源 币安永续（黄金、白银）异常", "Quote feed Binance USDⓈ-M futures problem",
            b.status().stream().filter(c -> BinanceFeed.isFutures(c.channel())).toList(), router.symbolsOf(f.name(), BinanceFeed.FUTURES), b.lastQuoteAt(true), now));
      } else {
        out.add(feedItem(f, now));
      }
    }
    if (feeds.feeds().size() >= 2) {
      List<String> backup = router.onBackup();
      out.add(new Item("quote.failover", "报价源切换到备源", "Quote feed failover", backup.isEmpty(),
          backup.isEmpty() ? "正常" : backup.size() + " 个品种正在用备源：" + String.join("、", backup)));
      List<String> dev = router.deviations();
      out.add(new Item("quote.deviation", "报价源价格偏差", "Quote feed deviation", dev.isEmpty(),
          dev.isEmpty() ? "正常" : dev.size() + " 个品种两家价格偏差超过阈值（默认 " + props.maxDeviation().movePointRight(2).stripTrailingZeros().toPlainString()
              + "%，可按类别、品种单独配），已暂停开仓（平仓照常，用主源价格）：" + String.join("、", dev)));
      List<String> sw = router.deviationSwitched();
      out.add(new Item("quote.deviation-switch", "报价源偏差切换到备源", "Quote feed deviation switch", sw.isEmpty(),
          sw.isEmpty() ? "正常" : sw.size() + " 个品种两家价格偏差超过阈值，已按策略切到备源（照常开仓）：" + String.join("、", sw)));
      List<String> un = router.deviationUnresolved();
      out.add(new Item("quote.deviation-unresolved", "偏差未解决、备源断了", "Quote deviation unresolved, backup lost", un.isEmpty(),
          un.isEmpty() ? "正常" : un.size() + " 个品种在偏差切换期间备源断了，已回到主源，但偏差没解决，暂停开仓（平仓照常）：" + String.join("、", un)));
    }
    if (router.stalePauseConfigured()) {
      List<String> st = router.stalePaused();
      out.add(new Item("quote.stale-pause", "报价过期暂停开仓", "Quote stale, opening paused", st.isEmpty(),
          st.isEmpty() ? "正常" : st.size() + " 个品种正在用的报价源过期（太久没有新报价，或数据商标了过期），已暂停开仓（平仓照常）：" + String.join("、", st)));
    }
    if (router.referenceCount() > 0) {
      List<String> ref = router.referenceDeviations();
      out.add(new Item("quote.reference", "报价和参考价偏差", "Quote vs reference price deviation", ref.isEmpty(),
          ref.isEmpty() ? "正常" : ref.size() + " 个品种和参考价偏差超过阈值，已暂停开仓（平仓照常）：" + String.join("、", ref)));
    }
    return out;
  }

  private Item feedItem(QuoteFeed f, Instant now) {
    return item("quote." + f.name(), "报价源 " + f.name() + " 异常", "Quote feed " + f.name() + " problem", f.status(), router.symbolsOf(f.name()), f.lastQuoteAt(), now);
  }

  /** 一项：这些连接有没连上的，或者这些品种有开市的、但超过 silence-alert 没收到报价 */
  private Item item(String code, String nameZh, String nameEn, List<QuoteFeed.ChannelStatus> st, List<String> symbols, Instant lastQuoteAt, Instant now) {
    List<String> problems = new ArrayList<>();
    for (QuoteFeed.ChannelStatus c : st) {
      if (c.state() != QuoteFeed.State.CONNECTED) {
        problems.add(c.channel() + " 连接" + (c.state() == QuoteFeed.State.CONNECTING ? "正在连接" : "没连上") + "（已重连 " + c.reconnects() + " 次"
            + (c.lastError() == null ? "" : "，最后的错误：" + c.lastError()) + "）");
      }
    }
    boolean anyOpen = symbols.stream().anyMatch(s -> catalog.isOpen(s, now));
    Instant last = lastQuoteAt == null ? startedAt : lastQuoteAt;
    Duration silent = Duration.between(last, Instant.now());
    if (anyOpen && silent.compareTo(props.silenceAlert()) > 0) {
      problems.add("开市的品种已经 " + silent.toSeconds() + " 秒没有收到这家的报价（阈值 " + props.silenceAlert().toSeconds() + " 秒）");
    }
    String detail = problems.isEmpty()
        ? "正常（" + st.stream().map(c -> c.channel() + " " + c.symbols() + " 个品种").collect(Collectors.joining("、")) + "）"
        : String.join("；", problems);
    return new Item(code, nameZh, nameEn, problems.isEmpty(), detail);
  }
}
