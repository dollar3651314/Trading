package app.quote.feed;

import app.quote.QuoteProperties;
import app.quote.catalog.QuoteSymbol;
import app.quote.catalog.SymbolCatalog;
import app.quote.pipeline.QuoteProcessor;
import app.quote.pipeline.RawQuote;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 按品种选报价源（内部文档 第 3、4 节）：
 * <ul>
 *   <li>每个品种的映射来自 {@link QuoteFeedsProperties#parsedRoutes()}，<b>只保留能用的报价源</b>（配了 token；币安看启用开关），
 *       再取<b>最前面的两个</b>作为主源、备源（第三个只在前两个有一个不能用时补上，例如加密货币"币安、AllTick、iTick"：
 *       币安开关关闭时就是以前的"AllTick 主、iTick 备"）。一个都没有的品种：{@code simulated} 模式下继续走模拟源，{@code live} 模式下没有报价；</li>
 *   <li>主备：主源这个品种超过 {@code failover-after} 没报价、备源有新报价 → 切备源；主源重新连续报价满 {@code failback-after} → 切回；
 *       切换在每条报价进来时判断，不用定时器；</li>
 *   <li>交叉校验：两家的报价都在 {@code cross-check-max-age} 以内时比较中间价，偏差超过 {@code max-deviation} →
 *       {@link QuoteProcessor#setDeviationPaused}（这个品种<b>只暂停开仓</b>，负责人 2026-10-17 选 B），并且这段时间<b>只用主源的价格</b>
 *       （正在用备源时立即切回主源），平仓、止盈止损、强平照常按主源价格执行；回到阈值以内或一边没有新价时恢复开仓；</li>
 *   <li>进主链路前：USDT 计价的映射乘 {@code usdt-usd-rate}；按品种小数位取整，买价向下、卖价向上（点差只会变宽）；</li>
 *   <li>报价源授权（第 2 批，技术方案 08 页）：授权检查启用时（生产），在用的源没有"交易用途"授权而另一家有授权且有新价，就用有授权的那家；
 *       两家都没有就照常推（报价带 tradable=false，trading-app 只显示不开仓）。最多用几家见 {@link #MAX_ACTIVE_FEEDS}。</li>
 *   <li>11/30 按品种 / 类别的保护参数（{@code quote.feeds.policies}，{@link QuoteFeedsProperties#policy}）：
 *       {@code failover-after}、{@code max-deviation} 可以按类别、品种覆盖；{@code on-deviation: switch} 时偏差过大改为切到备源（黄金：biquote 主、币安永续备），不暂停开仓；
 *       {@code stale-pause-after}：正在用的源超过这么久没新价、或者数据商标了过期（biquote stale=true）→ 暂停开仓（平仓照常），每秒检查一次，
 *       同时能切备源的照常切（被标过期的源当作没有新价）；</li>
 *   <li>11/30 参考价粗校验（{@code quote.feeds.references}，例如 EURUSD 对币安现货 EURUSDT）：偏差超过阈值 → 暂停开仓并告警，不切源；</li>
 *   <li>11/30 不允许转发原始报价的源（{@link #NO_REDISTRIBUTION}，biquote 条款）：对外接口的外部 Key 拿不到正在用它报价的品种。</li>
 *   <li>暂停开仓的原因（偏差 / 过期 / 参考价）在报价帧里都显示为 deviation，trading-app 照旧按"暂停开仓"处理。</li>
 * </ul>
 * 只有"当前使用的源"的报价交给 {@link QuoteProcessor}，之后的交易时段、质量守卫不变（拆进程后加点在 trading-app）。时间都用注入的时钟。
 */
@Component

public class QuoteRouter implements QuoteSink {

  private static final Logger log = LoggerFactory.getLogger(QuoteRouter.class);
  /** 一模一样的报价至少隔这么久再往下传一次（{@link #repeat}） */
  static final Duration SAME_QUOTE_RESEND = Duration.ofSeconds(1);
  private static final MathContext MC = MathContext.DECIMAL64;

  /** 报价模式（quote.market.source） */
  public enum Mode {
    /** 不启动任何报价源（后端测试） */
    NONE,
    /** 配了 token 的报价源接管它覆盖的品种，其余模拟（开发、测试环境） */
    SIMULATED,
    /** 只用真实报价源（生产） */
    LIVE
  }

  /** changedAt：这家买卖价最后一次变化的时间（价格冻结检查用） */
  private record Last(BigDecimal bid, BigDecimal ask, Instant receivedAt, Instant streakSince, Instant changedAt) {
    BigDecimal mid() {
      return bid.add(ask).divide(BigDecimal.TWO, MC);
    }
  }

  /** 一个品种的状态（按品种加锁） */
  private static final class Route {
    final String symbol;
    /** 能用的报价源里最前面的两个，主源在前 */
    final List<QuoteFeedsProperties.Route> feeds;
    final Map<String, Last> last = new HashMap<>();
    /** 当前用 feeds 里的第几个 */
    int active;
    boolean blocked;
    BigDecimal deviation;
    /** 11/30：偏差过大时按策略切到了备源（switch），偏差回落前不切回主源 */
    boolean devSwitched;
    /** 审查 🔴1：偏差切换后，偏差从什么时候起一直低于切回阈值（并且两边都有新价）；中途不满足就清空重新计时 */
    Instant devOkSince;
    /** 12/01 复审：偏差切换期间备源断了 → 先回到主源，但偏差没解决，暂停开仓（备源回来再按偏差判断） */
    boolean backupLost;
    /** 11/30：正在用的源过期（没新价或数据商标了 stale）而暂停开仓 */
    boolean stalePaused;
    /** 被数据商标成过期的报价源（biquote stale=true） */
    final Set<String> staleFeeds = new java.util.HashSet<>();
    /** 保护参数（品种 > 类别 > 全局），第一次用到时按品种类别算 */
    QuoteFeedsProperties.Policy policy;
    /** 上一次交给主链路的报价（哪家、买卖价、什么时候），去重用 */
    String sentFeed;
    BigDecimal sentBid;
    BigDecimal sentAsk;
    Instant sentAt;

    Route(String symbol, List<QuoteFeedsProperties.Route> feeds) {
      this.symbol = symbol;
      this.feeds = feeds;
    }

    String activeFeed() {
      return feeds.get(active).feed();
    }
  }

  /**
   * 每个品种最多用几家（主源 + 备源）。第一版沿用"前两家"（技术方案 02 页第 3 节，TD-13 A）；映射本来就是有序列表，
   * 以后拿到第三家的授权，把这里和 {@link #choose} 的主备规则扩成 N 家即可，配置和报价源接口不用改。
   */
  static final int MAX_ACTIVE_FEEDS = 2;

  private final Mode mode;
  private final TradingLicenses licenses;
  private final QuoteFeedsProperties props;
  private final QuoteProcessor processor;
  private final SymbolCatalog catalog;
  private final Clock clock;
  /** 有可用真实源的品种 */
  private final Map<String, Route> routes = new LinkedHashMap<>();
  /** 报价源|代码（大写） → 品种 */
  private final Map<String, Route> byCode = new HashMap<>();
  /** 报价源 → 连接 → 代码 */
  private final Map<String, Map<String, List<String>>> subscriptions = new LinkedHashMap<>();

  /** 11/30 参考价粗校验（例如 EURUSD 对币安 EURUSDT）的状态 */
  private static final class Reference {
    final String symbol;
    final String feed;
    final BigDecimal maxDeviation;
    Last last;
    boolean paused;
    BigDecimal deviation;

    Reference(String symbol, String feed, BigDecimal maxDeviation) {
      this.symbol = symbol;
      this.feed = feed;
      this.maxDeviation = maxDeviation;
    }
  }

  /** 报价源|代码 → 参考价 */
  private final Map<String, Reference> references = new HashMap<>();
  /** 不允许转发原始报价的报价源（biquote 条款）：对外接口（8085）的外部 Key 拿不到正在用它报价的品种（{@code open.Entitlements#resaleAllowed}） */
  public static final Set<String> NO_REDISTRIBUTION = Set.of(BiquoteFeed.NAME);

  /** 不检查授权（测试里直接构造用） */
  public QuoteRouter(QuoteProperties market, QuoteFeedsProperties props, QuoteProcessor processor, SymbolCatalog catalog, Clock clock, MeterRegistry metrics) {
    this(market, props, processor, catalog, clock, metrics, TradingLicenses.OFF);
  }

  @org.springframework.beans.factory.annotation.Autowired
  public QuoteRouter(QuoteProperties market, QuoteFeedsProperties props, QuoteProcessor processor, SymbolCatalog catalog, Clock clock, MeterRegistry metrics,
      TradingLicenses licenses) {
    this.mode = mode(market.source());
    this.licenses = licenses;
    this.props = props;
    this.processor = processor;
    this.catalog = catalog;
    this.clock = clock;
    Map<String, List<QuoteFeedsProperties.Route>> parsed = props.parsedRoutes();
    for (var e : parsed.entrySet()) {
      for (QuoteFeedsProperties.Route r : e.getValue()) validate(e.getKey(), r);
    }
    if (mode != Mode.NONE) {
      for (var e : parsed.entrySet()) {
        List<QuoteFeedsProperties.Route> usable = e.getValue().stream().filter(props::usable).limit(MAX_ACTIVE_FEEDS).toList();
        if (usable.isEmpty()) continue;
        Route route = new Route(e.getKey(), usable);
        routes.put(e.getKey(), route);
        for (QuoteFeedsProperties.Route r : usable) {
          Route dup = byCode.put(key(r.feed(), r.code()), route);
          if (dup != null) {
            throw new IllegalArgumentException("quote.feeds.routes：" + r.feed() + " 的代码 " + r.code() + " 同时用在 " + dup.symbol + " 和 " + e.getKey());
          }
          subscriptions.computeIfAbsent(r.feed(), k -> new LinkedHashMap<>()).computeIfAbsent(r.channel(), k -> new ArrayList<>()).add(r.code());
        }
      }
    }
    if (mode != Mode.NONE) {
      for (QuoteFeedsProperties.ReferenceCheck rc : props.references()) {
        QuoteFeedsProperties.Route src = QuoteFeedsProperties.Route.parse(rc.symbol(), rc.source());
        validate(rc.symbol(), src);
        String sym = rc.symbol().strip().toUpperCase(Locale.ROOT);
        if (!routes.containsKey(sym) || !props.usable(src)) continue;
        if (byCode.containsKey(key(src.feed(), src.code())) || references.containsKey(key(src.feed(), src.code()))) {
          throw new IllegalArgumentException("quote.feeds.references：" + src.feed() + " 的代码 " + src.code() + " 已经用在别的品种或参考价上");
        }
        references.put(key(src.feed(), src.code()), new Reference(sym, src.feed(), rc.maxDeviation() == null ? new BigDecimal("0.01") : rc.maxDeviation()));
        subscriptions.computeIfAbsent(src.feed(), k -> new LinkedHashMap<>()).computeIfAbsent(src.channel(), k -> new ArrayList<>()).add(src.code());
      }
    }
    Gauge.builder("fx.quote.route.backup", this, x -> x.onBackup().size()).description("正在用备源的品种数").register(metrics);
    processor.setRebaseConfirmer(this::independentAgrees);
    Gauge.builder("fx.quote.route.deviation", this, x -> x.deviations().size()).description("两家报价偏差过大、暂停开仓的品种数").register(metrics);
    if (!routes.isEmpty()) log.info("真实报价源接管 {} 个品种（报价模式 {}，报价源 {}）", routes.size(), mode, subscriptions.keySet());
  }

  public static Mode mode(String source) {
    if (source == null) return Mode.NONE;
    return switch (source.strip().toLowerCase(Locale.ROOT)) {
      case "simulated" -> Mode.SIMULATED;
      case "live" -> Mode.LIVE;
      default -> Mode.NONE;
    };
  }

  private static void validate(String symbol, QuoteFeedsProperties.Route r) {
    Set<String> channels = switch (r.feed()) {
      case AllTickFeed.NAME -> AllTickFeed.CHANNELS;
      case ITickFeed.NAME -> ITickFeed.CHANNELS;
      case BinanceFeed.NAME -> BinanceFeed.CHANNELS;
      case BiquoteFeed.NAME -> Set.of(BiquoteFeed.CHANNEL);
      default -> throw new IllegalArgumentException("quote.feeds.routes." + symbol + " 用了不认识的报价源 " + r.feed());
    };
    if (!channels.contains(r.channel())) {
      throw new IllegalArgumentException("quote.feeds.routes." + symbol + " 的 " + r.feed() + " 连接 " + r.channel() + " 不对，只能是 " + channels);
    }
  }

  private static String key(String feed, String code) {
    return feed + "|" + code.toUpperCase(Locale.ROOT);
  }

  public Mode mode() {
    return mode;
  }

  /** 这个品种的交易报价来自真实源（不是模拟源）：{@code live} 模式下全部是，{@code simulated} 模式下有配了 token 的映射的才是 */
  public boolean liveTrading(String symbol) {
    return mode == Mode.LIVE || (mode == Mode.SIMULATED && routes.containsKey(symbol));
  }

  /** 每家报价源要订阅的代码（按连接分）；没有配 token、没打开开关、或者没排进前两个的报价源不在里面 */
  public Map<String, Map<String, List<String>>> subscriptions() {
    return subscriptions;
  }

  /** 品种当前在用的报价源（后台品种页）；没有报价源时为空 */
  public Optional<QuoteSource> current(String symbol) {
    Route r = routes.get(symbol);
    if (r == null) return mode == Mode.SIMULATED ? Optional.of(new QuoteSource("simulated", null)) : Optional.empty();
    synchronized (r) {
      String state = r.blocked || r.stalePaused || r.backupLost || referencePaused(symbol) ? "deviation" : r.active == 0 ? "primary" : "backup";
      return Optional.of(new QuoteSource(r.activeFeed(), state));
    }
  }

  /** 正在用备源的品种 */
  public List<String> onBackup() {
    List<String> out = new ArrayList<>();
    for (Route r : routes.values()) {
      synchronized (r) {
        if (r.active != 0) out.add(r.symbol + "（" + r.activeFeed() + "）");
      }
    }
    return out;
  }

  /** 偏差过大、暂停开仓的品种和偏差（百分比） */
  public List<String> deviations() {
    List<String> out = new ArrayList<>();
    for (Route r : routes.values()) {
      synchronized (r) {
        if (r.blocked) out.add(r.symbol + " " + r.deviation.movePointRight(2).setScale(2, RoundingMode.HALF_UP).toPlainString() + "%");
      }
    }
    return out;
  }

  /** 这家报价源负责的品种（告警看"开市的品种有没有报价"用） */
  public List<String> symbolsOf(String feed) {
    return routes.values().stream().filter(r -> r.feeds.stream().anyMatch(x -> x.feed().equals(feed))).map(r -> r.symbol).toList();
  }

  /** 用到这家报价源某种连接（例如币安的 futures）的品种 */
  public List<String> symbolsOf(String feed, String channel) {
    return routes.values().stream().filter(r -> r.feeds.stream().anyMatch(x -> x.feed().equals(feed) && x.channel().equals(channel))).map(r -> r.symbol).toList();
  }

  /**
   * 12/01 复审：质量守卫把报价一直判成异常时，另一家（备源或参考价）是否在正常阈值内认同这个价位——认同才自动重新起算基准。
   * 另一家要有 cross-check-max-age 以内的新价；阈值用这个品种的 max-deviation（参考价用它自己的阈值）
   */
  public boolean independentAgrees(String symbol, BigDecimal mid) {
    Instant now = clock.instant();
    Route r = routes.get(symbol);
    if (r == null) return false;
    synchronized (r) {
      BigDecimal max = policy(r).maxDeviation();
      for (QuoteFeedsProperties.Route f : r.feeds) {
        if (f.feed().equals(r.activeFeed())) continue;
        Last l = r.last.get(f.feed());
        if (fresh(l, now, props.crossCheckMaxAge()) && mid.subtract(l.mid()).abs().divide(l.mid(), MC).compareTo(max) <= 0) return true;
      }
    }
    for (Reference x : references.values()) {
      if (!x.symbol.equals(symbol)) continue;
      synchronized (x) {
        if (fresh(x.last, now, props.crossCheckMaxAge()) && mid.subtract(x.last.mid()).abs().divide(x.last.mid(), MC).compareTo(x.maxDeviation) <= 0) return true;
      }
    }
    return false;
  }

  /** 这家报价源负责的品种现在有没有开市的 */
  public boolean anyOpen(String feed, Instant now) {
    return symbolsOf(feed).stream().anyMatch(sym -> catalog.isOpen(sym, now));
  }

  /** 11/30：因为报价过期暂停开仓的品种 */
  public List<String> stalePaused() {
    List<String> out = new ArrayList<>();
    for (Route r : routes.values()) {
      synchronized (r) {
        if (r.stalePaused) out.add(r.symbol + "（" + r.activeFeed() + "）");
      }
    }
    return out;
  }

  /** 11/30：偏差过大、按策略切到备源的品种 */
  public List<String> deviationSwitched() {
    List<String> out = new ArrayList<>();
    for (Route r : routes.values()) {
      synchronized (r) {
        if (r.devSwitched) out.add(r.symbol + " → " + r.activeFeed() + (r.deviation == null ? "" : "（偏差 " + pct(r.deviation) + "）")
            + (r.backupLost ? "（备源断了，已回到主源并暂停开仓）" : ""));
      }
    }
    return out;
  }

  /** 12/01 复审：偏差切换期间备源断了、回到主源并暂停开仓的品种 */
  public List<String> deviationUnresolved() {
    List<String> out = new ArrayList<>();
    for (Route r : routes.values()) {
      synchronized (r) {
        if (r.backupLost) out.add(r.symbol + "（偏差 " + pct(r.deviation) + "，备源 " + r.feeds.get(1).feed() + " 没有报价）");
      }
    }
    return out;
  }

  /** 11/30：参考价粗校验偏差过大、暂停开仓的品种 */
  public List<String> referenceDeviations() {
    List<String> out = new ArrayList<>();
    for (Reference x : references.values()) {
      synchronized (x) {
        if (x.paused) out.add(x.symbol + " 对 " + x.feed + " 偏差 " + pct(x.deviation));
      }
    }
    return out;
  }

  /** 配了参考价粗校验的品种数（告警项要不要出现） */
  public int referenceCount() {
    return references.size();
  }

  /** 有没有品种配了"过期暂停开仓"（告警项要不要出现） */
  public boolean stalePauseConfigured() {
    return routes.values().stream().anyMatch(r -> positive(policy(r).stalePauseAfter()) || positive(policy(r).frozenPauseAfter()));
  }

  private static boolean positive(Duration d) {
    return d != null && d.isPositive();
  }

  private boolean referencePaused(String symbol) {
    for (Reference x : references.values()) {
      if (x.symbol.equals(symbol) && x.paused) return true;
    }
    return false;
  }

  private static String pct(BigDecimal d) {
    return d == null ? "?" : d.movePointRight(2).setScale(2, RoundingMode.HALF_UP).toPlainString() + "%";
  }

  private QuoteFeedsProperties.Policy policy(Route r) {
    QuoteFeedsProperties.Policy p = r.policy;
    if (p == null) {
      String cat = catalog.get(r.symbol).map(QuoteSymbol::category).orElse(null);
      p = props.policy(r.symbol, cat);
      if (cat != null) r.policy = p;
    }
    return p;
  }

  @Override
  public void onStale(String feed, String code, boolean stale) {
    Route r = byCode.get(key(feed, code));
    if (r == null) return;
    synchronized (r) {
      boolean changed = stale ? r.staleFeeds.add(feed) : r.staleFeeds.remove(feed);
      if (changed) log.warn("品种 {} 的报价源 {} {}", r.symbol, feed, stale ? "标了报价过期（stale）" : "报价恢复正常");
      Instant now = clock.instant();
      choose(r, now); // 被标过期的源当作没有新价：有备源就切过去
      checkStale(r, now);
    }
  }

  /** 每秒查一次：正在用的源多久没新价（过期暂停开仓） */
  @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 1000, initialDelay = 5000)
  public void checkStaleAll() {
    Instant now = clock.instant();
    for (Route r : routes.values()) {
      synchronized (r) {
        choose(r, now); // 主源断了、备源也一直没推新价时，也按时切换
        checkStale(r, now);
      }
    }
  }

  /**
   * 正在用的源超过 stale-pause-after 没新价、或者被数据商标了过期、或者买卖价超过 frozen-pause-after 一点没变（价格冻结，审查 🟡3）
   * → 暂停开仓（平仓照常）；恢复了自动取消
   */
  private void checkStale(Route r, Instant now) {
    QuoteFeedsProperties.Policy pol = policy(r);
    Duration after = pol.stalePauseAfter();
    Duration frozen = pol.frozenPauseAfter();
    boolean checkAge = after != null && after.isPositive();
    boolean checkFrozen = frozen != null && frozen.isPositive();
    if (!checkAge && !checkFrozen) return;
    if (!catalog.isOpen(r.symbol, now)) {
      setStale(r, false); // 休市不算过期
      return;
    }
    Last a = r.last.get(r.activeFeed());
    boolean stale = r.staleFeeds.contains(r.activeFeed())
        || (checkAge && (a == null || Duration.between(a.receivedAt(), now).compareTo(after) > 0))
        || (checkFrozen && a != null && Duration.between(a.changedAt(), now).compareTo(frozen) > 0);
    setStale(r, stale);
  }

  private void setStale(Route r, boolean stale) {
    if (stale == r.stalePaused) return;
    r.stalePaused = stale;
    if (stale) log.warn("品种 {} 正在用的报价源 {} 过期（太久没有新报价、价格冻结或数据商标了过期），暂停开仓", r.symbol, r.activeFeed());
    else log.info("品种 {} 报价恢复，恢复开仓", r.symbol);
    processor.setOpenPaused(r.symbol, "stale", stale);
  }

  /** 参考价粗校验：品种当前的中间价和参考源对比 */
  private void referenceCheck(Reference x, Route r, Instant now) {
    Last a = r.last.get(r.activeFeed());
    boolean pause = false;
    BigDecimal dev = null;
    if (fresh(a, now, props.crossCheckMaxAge()) && fresh(x.last, now, props.crossCheckMaxAge())) {
      dev = a.mid().subtract(x.last.mid()).abs().divide(x.last.mid(), MC);
      pause = dev.compareTo(x.maxDeviation) > 0;
    } // 一边没有新价时恢复（和两家交叉校验一样）；品种自己的源没新价由"过期暂停开仓"管
    x.deviation = dev;
    if (pause != x.paused) {
      x.paused = pause;
      if (pause) log.warn("品种 {} 和参考价 {} 偏差 {}，超过阈值 {}，暂停开仓", x.symbol, x.feed, dev, x.maxDeviation);
      else log.info("品种 {} 和参考价恢复一致，恢复开仓", x.symbol);
      processor.setOpenPaused(x.symbol, "reference", pause);
    }
  }

  @Override
  public void onQuote(String feed, String code, BigDecimal bid, BigDecimal ask, Instant time) {
    Reference ref = references.get(key(feed, code));
    if (ref != null) {
      onReference(ref, code, bid, ask);
      return;
    }
    Route r = byCode.get(key(feed, code));
    if (r == null) return; // 没订阅的代码
    Optional<QuoteSymbol> spec = catalog.get(r.symbol);
    if (spec.isEmpty()) return; // 停用的品种
    if (code.toUpperCase(Locale.ROOT).endsWith("USDT") && props.usdtUsdRate().compareTo(BigDecimal.ONE) != 0) {
      bid = bid.multiply(props.usdtUsdRate(), MC);
      ask = ask.multiply(props.usdtUsdRate(), MC);
    }
    int digits = spec.get().digits();
    bid = bid.setScale(digits, RoundingMode.FLOOR);
    ask = ask.setScale(digits, RoundingMode.CEILING);
    if (bid.signum() <= 0 || ask.signum() <= 0) return;
    Instant now = clock.instant();
    RawQuote out = null;
    synchronized (r) {
      Last prev = r.last.get(feed);
      boolean gap = prev == null || Duration.between(prev.receivedAt(), now).compareTo(policy(r).failoverAfter()) > 0;
      boolean same = prev != null && prev.bid().compareTo(bid) == 0 && prev.ask().compareTo(ask) == 0;
      r.last.put(feed, new Last(bid, ask, now, gap ? now : prev.streakSince(), same ? prev.changedAt() : now));
      choose(r, now);
      crossCheck(r, now);
      checkStale(r, now);
      if (feed.equals(r.activeFeed()) && !repeat(r, feed, bid, ask, now)) {
        out = new RawQuote(r.symbol, bid, ask, time == null ? now : time);
        r.sentFeed = feed;
        r.sentBid = bid;
        r.sentAsk = ask;
        r.sentAt = now;
      }
    }
    if (out != null) processor.submit(out);
    for (Reference x : references.values()) {
      if (x.symbol.equals(r.symbol)) {
        synchronized (r) {
          synchronized (x) {
            referenceCheck(x, r, now);
          }
        }
      }
    }
  }

  private void onReference(Reference x, String code, BigDecimal bid, BigDecimal ask) {
    if (code.toUpperCase(Locale.ROOT).endsWith("USDT") && props.usdtUsdRate().compareTo(BigDecimal.ONE) != 0) {
      bid = bid.multiply(props.usdtUsdRate(), MC);
      ask = ask.multiply(props.usdtUsdRate(), MC);
    }
    Instant now = clock.instant();
    Route r = routes.get(x.symbol);
    if (r == null) return;
    synchronized (r) {
      synchronized (x) {
        x.last = new Last(bid, ask, now, now, now);
        referenceCheck(x, r, now);
      }
    }
  }

  /**
   * 和上一次交给主链路的报价一模一样（同一家、按品种位数取整后买卖价都没变），并且离上一次还不到 {@link #SAME_QUOTE_RESEND}：不再往下传。
   * 币安 bookTicker 在挂单数量变了时也推送（价格没变），取整后相同的也很多：以前每条都进主链路（处理、K 线、推给 trading-app、撮合检查查库），
   * 测试环境闲着时 quote-app 一个核 59%、trading-app 29%、MySQL 30%（每秒 1,500 条查询）；去重后都在 5% 左右（11/18 开发机实测）。
   * 价格一变立即传；没变也至少每秒传一次，"多久没报价"的判断（5 秒算过期）不受影响。只省掉没有新信息的重复报价
   */
  private static boolean repeat(Route r, String feed, BigDecimal bid, BigDecimal ask, Instant now) {
    return feed.equals(r.sentFeed) && bid.compareTo(r.sentBid) == 0 && ask.compareTo(r.sentAsk) == 0
        && Duration.between(r.sentAt, now).compareTo(SAME_QUOTE_RESEND) < 0;
  }

  private boolean fresh(Last l, Instant now, Duration within) {
    return l != null && Duration.between(l.receivedAt(), now).compareTo(within) <= 0;
  }

  /** 主备切换 */
  private void choose(Route r, Instant now) {
    if (r.feeds.size() < 2) return;
    Last p = r.last.get(r.feeds.get(0).feed());
    Last b = r.last.get(r.feeds.get(1).feed());
    Duration failover = policy(r).failoverAfter();
    boolean pFresh = fresh(p, now, failover) && !r.staleFeeds.contains(r.feeds.get(0).feed());
    boolean bFresh = fresh(b, now, failover) && !r.staleFeeds.contains(r.feeds.get(1).feed());
    if (r.active == 0) {
      if (!pFresh && bFresh) {
        r.active = 1;
        log.warn("品种 {} 主报价源 {} 超过 {} 秒没有报价（或标了过期），切到备源 {}", r.symbol, r.feeds.get(0).feed(), failover.toSeconds(), r.feeds.get(1).feed());
      }
    } else if (!r.devSwitched && pFresh && (!bFresh || Duration.between(p.streakSince(), now).compareTo(props.failbackAfter()) >= 0)
        && !keepLicensedBackup(r, bFresh)) {
      r.active = 0;
      log.info("品种 {} 主报价源 {} 已恢复，切回主源", r.symbol, r.feeds.get(0).feed());
    }
    preferLicensed(r, pFresh, bFresh);
  }

  /** 授权检查启用时：备源有交易用途授权、主源没有，备源又有新价，就不切回主源 */
  private boolean keepLicensedBackup(Route r, boolean bFresh) {
    return licenses.enforced() && bFresh && !licenses.tradingUse(r.feeds.get(0).feed(), r.symbol) && licenses.tradingUse(r.feeds.get(1).feed(), r.symbol);
  }

  /**
   * 授权检查启用时（生产）：在用的源没有"交易用途"授权、另一家有授权并且有新价 → 改用有授权的那家（技术方案 08 页：当前源没授权就切到有授权的备源）。
   * 两家都没有授权时不动（报价照常推，trading-app 只显示不开仓）。
   */
  private void preferLicensed(Route r, boolean pFresh, boolean bFresh) {
    if (!licenses.enforced()) return;
    int other = 1 - r.active;
    boolean otherFresh = other == 0 ? pFresh : bFresh;
    if (!licenses.tradingUse(r.activeFeed(), r.symbol) && otherFresh && licenses.tradingUse(r.feeds.get(other).feed(), r.symbol)) {
      r.active = other;
      log.info("品种 {} 改用有交易用途授权的报价源 {}", r.symbol, r.activeFeed());
    }
  }

  /**
   * switch 策略（审查 🔴1 加回差带）：偏差超过 max-deviation → 切到备源；之后要偏差低于 switch-back-deviation（默认一半）、两边都有新价，
   * <b>连续满 failback-after</b> 才切回主源，中间任何一次不满足就重新计时。偏差在阈值附近来回时不会来回切。
   */
  private void switchOnDeviation(Route r, QuoteFeedsProperties.Policy pol, BigDecimal dev, boolean over, Instant now) {
    if (!r.devSwitched) {
      if (!over) return;
      r.devSwitched = true;
      r.devOkSince = null;
      r.deviation = dev;
      if (r.active != 1) r.active = 1;
      log.warn("品种 {} 两家报价偏差 {}，超过阈值 {}，按策略切到备源 {}", r.symbol, dev, pol.maxDeviation(), r.feeds.get(1).feed());
      return;
    }
    // 12/01 复审：备源超过 failover-after 没新价、主源有新价 → 回到主源，但偏差没解决：暂停开仓并告警
    Last p = r.last.get(r.feeds.get(0).feed());
    Last b = r.last.get(r.feeds.get(1).feed());
    boolean bFresh = fresh(b, now, pol.failoverAfter()) && !r.staleFeeds.contains(r.feeds.get(1).feed());
    boolean pFresh = fresh(p, now, pol.failoverAfter()) && !r.staleFeeds.contains(r.feeds.get(0).feed());
    if (!bFresh && pFresh) {
      if (!r.backupLost) {
        r.backupLost = true;
        log.warn("品种 {} 偏差切换期间备源 {} 超过 {} 秒没有报价，回到主源 {}，偏差还没解决，暂停开仓", r.symbol, r.feeds.get(1).feed(), pol.failoverAfter().toSeconds(),
            r.feeds.get(0).feed());
        processor.setOpenPaused(r.symbol, "deviation-unresolved", true);
      }
      r.active = 0;
      r.devOkSince = null;
      return;
    }
    if (r.backupLost && bFresh) {
      r.backupLost = false;
      log.info("品种 {} 备源 {} 恢复，按偏差切换的规则继续用备源，恢复开仓", r.symbol, r.feeds.get(1).feed());
      processor.setOpenPaused(r.symbol, "deviation-unresolved", false);
    }
    if (r.backupLost) return; // 两边都没新价：保持暂停
    if (r.active != 1) r.active = 1;
    boolean ok = dev != null && dev.compareTo(pol.switchBack()) < 0;
    if (dev != null && !ok) r.deviation = dev;
    if (!ok) {
      r.devOkSince = null;
      return;
    }
    if (r.devOkSince == null) r.devOkSince = now;
    if (Duration.between(r.devOkSince, now).compareTo(props.failbackAfter()) >= 0) {
      r.devSwitched = false;
      r.devOkSince = null;
      r.deviation = null;
      r.active = 0;
      log.info("品种 {} 两家报价偏差连续 {} 秒低于 {}，切回主源 {}", r.symbol, props.failbackAfter().toSeconds(), pol.switchBack(), r.feeds.get(0).feed());
    }
  }

  /**
   * 交叉校验：两家的中间价偏差超过阈值时，按策略二选一：
   * pause（默认）→ 暂停开仓，并固定用主源（主源这时一定有新价）；
   * switch（11/30 黄金：biquote 主、币安永续备）→ 切到备源、不暂停开仓，发告警；偏差回落前不切回主源。
   */
  private void crossCheck(Route r, Instant now) {
    if (r.feeds.size() < 2) return;
    QuoteFeedsProperties.Policy pol = policy(r);
    BigDecimal max = pol.maxDeviation();
    Last p = r.last.get(r.feeds.get(0).feed());
    Last b = r.last.get(r.feeds.get(1).feed());
    BigDecimal dev = null;
    if (fresh(p, now, props.crossCheckMaxAge()) && fresh(b, now, props.crossCheckMaxAge())) {
      dev = p.mid().subtract(b.mid()).abs().divide(b.mid(), MC);
    }
    boolean over = dev != null && dev.compareTo(max) > 0;
    if (pol.switchOnDeviation()) {
      if (r.blocked) { // 策略改过（理论上不会）：先把暂停清掉
        r.blocked = false;
        processor.setDeviationPaused(r.symbol, false);
      }
      switchOnDeviation(r, pol, dev, over, now);
      return;
    }
    boolean block = over;
    if (block != r.blocked) {
      r.blocked = block;
      if (block) {
        log.warn("品种 {} 两家报价偏差 {}（{} {} / {} {}），超过阈值 {}，暂停开仓，用主源价格", r.symbol, dev.toPlainString(), r.feeds.get(0).feed(), p.mid(),
            r.feeds.get(1).feed(), b.mid(), max);
      } else {
        log.info("品种 {} 两家报价偏差恢复正常，恢复开仓", r.symbol);
      }
      processor.setDeviationPaused(r.symbol, block);
    }
    if (block && r.active != 0) {
      r.active = 0;
      log.info("品种 {} 两家报价偏差期间切回主源 {}", r.symbol, r.feeds.get(0).feed());
    }
    if (block) r.deviation = dev;
  }
}
