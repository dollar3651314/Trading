package app.quote.pipeline;

import app.quote.QuoteProperties;
import app.quote.catalog.QuoteSymbol;
import app.quote.catalog.SymbolCatalog;
import app.quote.kline.KlineService;
import app.quote.stream.QuoteStream;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 报价主链路（拆分前 trading-app 的 {@code market.quote.QuoteProcessor} 的前半段）：报价 → 交易时段 → 质量守卫 → 最新报价 → K 线 → 内部 WebSocket。
 * <b>不加点</b>（TQ-3 B：加点、逐笔、撮合在 trading-app 收到以后做）。K 线用干净的中间价（和拆分前一样不含加点），只在报价服务里算（技术方案 02 页第 2 节第 4 条）。
 * 按品种分到固定的处理线程（同一品种严格按顺序，序号也按这个顺序编），不同品种并行。
 * <ul>
 *   <li>正常报价每条都推；不正常（休市、异常、过期、长时间不变）只在状态变化时推一条（价格是上一条正常报价），不重复推；</li>
 *   <li>两家报价源偏差过大（{@link #setDeviationPaused}，由 {@code feed.QuoteRouter} 设置）只改报价的 {@code state}，报价照常；
 *       状态变了立即把最新报价按新状态再推一条，trading-app 马上知道要不要暂停开仓；</li>
 *   <li>官网"示例行情"（{@link #submitSample}）：真实源接管的品种，模拟价单独推 {@code sample}，不进交易链路。</li>
 * </ul>
 * 监控：每个品种最后一次收到原始报价的时间（指标 {@code fx_quote_age_seconds}），收到的报价数 {@code fx_quotes_received_total}。
 */
@Component
public class QuoteProcessor {

  private static final Logger log = LoggerFactory.getLogger(QuoteProcessor.class);
  private static final int STRIPES = 8;

  private final SymbolCatalog catalog;
  private final QuoteProperties props;
  private final QualityGuard guard;
  private final QuoteStream stream;
  private final KlineService klines;
  private final Map<String, CleanQuote> book = new ConcurrentHashMap<>();
  private final ExecutorService[] stripes = new ExecutorService[STRIPES];
  private final Clock clock;
  private final Map<String, Instant> lastReceived = new ConcurrentHashMap<>();
  /** 11/30：开市时每个品种最近一条正常（FRESH）报价的时间、第一次收到报价的时间、最近一条的状态（一直收到报价但没有正常报价的告警用） */
  private final Map<String, Instant> lastFresh = new ConcurrentHashMap<>();
  private final Map<String, Instant> firstOpenReceived = new ConcurrentHashMap<>();
  private final Map<String, Instant> lastOpenReceived = new ConcurrentHashMap<>();
  private final Map<String, QuoteStatus> lastStatus = new ConcurrentHashMap<>();
  private final MeterRegistry metrics;
  private final Counter received;
  /** 品种 → 暂停开仓的原因 */
  private final Map<String, Set<String>> openPaused = new ConcurrentHashMap<>();

  QuoteProcessor(SymbolCatalog catalog, QuoteProperties props, Clock clock, MeterRegistry metrics, QuoteStream stream, KlineService klines) {
    this.klines = klines;
    this.catalog = catalog;
    this.props = props;
    this.guard = new QualityGuard(props, sym -> catalog.get(sym).map(app.quote.catalog.QuoteSymbol::category).orElse(null), catalog::isOpen,
        sym -> lastSaved(klines, sym));
    this.clock = clock;
    this.metrics = metrics;
    this.stream = stream;
    this.received = Counter.builder("fx.quotes.received").description("收到的原始报价条数（含被质量守卫拦下和休市的）").register(metrics);
    for (int i = 0; i < STRIPES; i++) {
      int n = i;
      stripes[i] = Executors.newSingleThreadExecutor(r -> new Thread(r, "quote-" + n));
    }
  }

  /** 报价源调用：交给该品种的处理线程 */
  public void submit(RawQuote q) {
    onStripe(q.symbol(), () -> process(q));
  }

  private void onStripe(String symbol, Runnable r) {
    stripes[Math.floorMod(symbol.hashCode(), STRIPES)].execute(() -> {
      try {
        r.run();
      } catch (RuntimeException e) {
        log.error("处理报价失败 {}", symbol, e);
      }
    });
  }

  /** 处理一条报价，返回质量状态。测试里直接调用 */
  public QuoteStatus process(RawQuote q) {
    Optional<QuoteSymbol> spec = catalog.get(q.symbol());
    if (spec.isEmpty()) return QuoteStatus.ABNORMAL; // 没有配置的品种直接丢弃
    Instant now = clock.instant();
    received(q.symbol(), now);
    if (!catalog.isOpen(q.symbol(), now)) {
      mark(q.symbol(), QuoteStatus.MARKET_CLOSED);
      return QuoteStatus.MARKET_CLOSED;
    }
    QuoteStatus st = guard.evaluate(q, now);
    Instant prevOpen = lastOpenReceived.put(q.symbol(), now);
    if (prevOpen == null || Duration.between(prevOpen, now).compareTo(Duration.ofMinutes(1)) > 0) firstOpenReceived.put(q.symbol(), now); // 刚开市或断了又来：重新起算
    lastStatus.put(q.symbol(), st);
    if (st == QuoteStatus.FRESH || st == QuoteStatus.NO_QUOTE) lastFresh.put(q.symbol(), now); // 价格一直没变（NO_QUOTE）不算被拒：报价停了另有告警
    if (st != QuoteStatus.FRESH) {
      mark(q.symbol(), st);
      return st;
    }
    CleanQuote c = new CleanQuote(q.symbol(), q.bid(), q.ask(), q.time(), QuoteStatus.FRESH, true);
    book.put(q.symbol(), c);
    klines.accept(q.symbol(), QualityGuard.mid(q.bid(), q.ask()), q.time());
    stream.publish(c);
    return st;
  }

  /** 不正常的报价：保留上一条价格，状态变了才推 */
  private void mark(String symbol, QuoteStatus st) {
    CleanQuote prev = book.get(symbol);
    if (prev == null || prev.status() == st) return;
    CleanQuote c = prev.withStatus(st);
    book.put(symbol, c);
    stream.publish(c);
  }

  private void received(String symbol, Instant now) {
    received.increment();
    if (lastReceived.put(symbol, now) == null) {
      Gauge.builder("fx.quote.age", () -> {
        Instant t = lastReceived.get(symbol);
        return t == null ? Double.NaN : (clock.millis() - t.toEpochMilli()) / 1000.0;
      }).description("这个品种最后一次收到报价距今的秒数").baseUnit("seconds").tag("symbol", symbol).register(metrics);
    }
  }

  /**
   * 报价源偏差（两家价格对不上）：trading-app 暂停这个品种<b>开仓</b>；偏差回落后恢复。变了就在处理线程上把最新报价按新状态再推一条。
   */
  public void setDeviationPaused(String symbol, boolean paused) {
    setOpenPaused(symbol, "deviation", paused);
  }

  /**
   * 11/30：按原因暂停/恢复这个品种开仓（deviation 两家偏差 / stale 正在用的源过期 / reference 参考价粗校验偏差）。
   * 报价帧的状态由 {@code QuoteRouter.current} 给出（任何一个原因都显示 deviation，trading-app 照旧"暂停开仓"，不用改）；
   * 这里只在"有没有暂停"变了时把最新报价按新状态再推一条。
   */
  public void setOpenPaused(String symbol, String reason, boolean paused) {
    boolean[] changed = {false};
    openPaused.compute(symbol, (k, set) -> {
      Set<String> s2 = set == null ? ConcurrentHashMap.newKeySet() : set;
      boolean before = !s2.isEmpty();
      if (paused) s2.add(reason);
      else s2.remove(reason);
      changed[0] = before != !s2.isEmpty();
      return s2.isEmpty() ? null : s2;
    });
    if (changed[0]) onStripe(symbol, () -> {
      CleanQuote c = book.get(symbol);
      if (c != null) stream.publish(c);
    });
  }

  /** 这个品种是否因为报价源问题暂停开仓（任何一个原因） */
  public boolean isDeviationPaused(String symbol) {
    return openPaused.containsKey(symbol);
  }

  /** 暂停开仓的原因（没有暂停时为空） */
  public Set<String> openPausedReasons(String symbol) {
    Set<String> s = openPaused.get(symbol);
    return s == null ? Set.of() : Set.copyOf(s);
  }

  /** 重启后质量守卫的基准：最后一根已保存的 1 分钟 K 线的收盘价，时间取这根 K 线结束的时刻 */
  static Optional<QualityGuard.Seed> lastSaved(KlineService klines, String symbol) {
    List<app.quote.kline.Bar> bars = klines.history(symbol, app.quote.protocol.Timeframe.M1, 1);
    if (bars.isEmpty()) return Optional.empty();
    app.quote.kline.Bar b = bars.getLast();
    return Optional.of(new QualityGuard.Seed(b.close(), Instant.ofEpochSecond(b.time() + app.quote.protocol.Timeframe.M1.seconds)));
  }

  /** 质量守卫：备源 / 参考价是否认同某个价位（{@code feed.QuoteRouter} 设置，情况 (b) 自动重新起算基准用） */
  public void setRebaseConfirmer(java.util.function.BiPredicate<String, BigDecimal> c) {
    guard.setConfirmer(c);
  }

  /**
   * 11/30：开市时最近 1 分钟内还在收到报价、但超过 after 没有一条正常（FRESH；价格一直没变的 NO_QUOTE 也不算）的品种 → 最近的状态。
   * 质量守卫的"等确认"只管跳变、波动；点差太大、时间戳差太多、买卖倒挂这类拒绝不会进等确认，靠这里发现
   */
  public Map<String, String> notFresh(Instant now, Duration after) {
    Map<String, String> out = new java.util.TreeMap<>();
    lastOpenReceived.forEach((sym, last) -> {
      if (Duration.between(last, now).compareTo(Duration.ofMinutes(1)) > 0) return; // 最近没有报价（休市、断了）：别的告警管
      if (!catalog.isOpen(sym, now)) return;
      Instant fresh = lastFresh.get(sym);
      Instant run = firstOpenReceived.get(sym);
      Instant base = fresh == null || (run != null && run.isAfter(fresh)) ? run : fresh;
      if (base != null && Duration.between(base, now).compareTo(after) > 0) out.put(sym, String.valueOf(lastStatus.get(sym)));
    });
    return out;
  }

  /** 质量守卫：报价一直被判异常、等确认的品种 → 最新被拒的价格 */
  public Map<String, BigDecimal> guardHeld() {
    return guard.held();
  }

  /** 质量守卫：since 以后"管理员确认了、但下一条报价对不上确认价"的记录 */
  public java.util.List<QualityGuard.Rebase> guardConfirmMismatches(Instant since) {
    return guard.confirmMismatches(since);
  }

  /** 质量守卫：since 以后重新起算基准的记录 */
  public java.util.List<QualityGuard.Rebase> guardRebases(Instant since) {
    return guard.rebases(since);
  }

  /**
   * 管理员确认重新起算基准（服务器命令 sudo trading quote-rebase 经 {@link GuardRebaseRequests}）：在这个品种的处理线程上做，最多等 5 秒。
   * 只对正在等确认的品种有效
   */
  public boolean confirmGuardRebase(String symbol, String by) {
    java.util.concurrent.CompletableFuture<Boolean> f = new java.util.concurrent.CompletableFuture<>();
    onStripe(symbol, () -> f.complete(guard.confirmRebase(symbol, clock.instant(), by)));
    try {
      return f.get(5, java.util.concurrent.TimeUnit.SECONDS);
    } catch (Exception e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      return false;
    }
  }

  /** 官网"示例行情"：模拟价直接推 sample（不经过质量守卫，不进交易链路） */
  public void submitSample(RawQuote q) {
    if (catalog.get(q.symbol()).isPresent()) stream.sample(q.symbol(), q.bid(), q.ask(), q.time());
  }

  /** 这个品种最后一次收到原始报价的时间；从没收到过时为空 */
  public Optional<Instant> lastReceived(String symbol) {
    return Optional.ofNullable(lastReceived.get(symbol));
  }

  /** 最新报价；超过 staleAfter 没更新视为不可成交（STALE）；从没收到过时为空 */
  public Optional<CleanQuote> latest(String symbol) {
    CleanQuote q = book.get(symbol);
    if (q == null) return Optional.empty();
    boolean fresh = q.executable() && clock.millis() - q.time().toEpochMilli() <= props.staleAfter().toMillis();
    return Optional.of(fresh ? q : new CleanQuote(q.symbol(), q.bid(), q.ask(), q.time(), q.executable() ? QuoteStatus.STALE : q.status(), false));
  }

  @PreDestroy
  void stop() {
    for (ExecutorService e : stripes) e.shutdownNow();
  }
}
