package app.quote.feed;

import com.microsoft.signalr.HubConnection;
import com.microsoft.signalr.HubConnectionBuilder;
import com.microsoft.signalr.HubConnectionState;
import com.microsoft.signalr.TransportEnum;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * biquote 实时报价（11/30 Amos 批准的路由：外汇唯一源、黄金主源、加密货币备源）。免费、不要 Key；条款允许商用和给用户看，<b>不允许转发原始报价</b>。
 * 接口要点（出处 https://biquote.io/docs/ ，2026-11-30 读过）：
 * <ul>
 *   <li>SignalR hub {@code https://biquote.io/hubs/tick}：连上后调 {@code Subscribe(string[])}（代码大写、不带斜杠，例如 EURUSD、XAUUSD、BTCUSD），
 *       服务器推 {@code ReceiveTick(tick)}，tick 里有 symbol、bid、ask、mid、timestamp（ISO 8601 UTC）、source，可能有 stale、quoteAgeSeconds；</li>
 *   <li><b>订阅不会跟着重连恢复</b>：每次连上都重新 Subscribe；</li>
 *   <li>WebSocket 不计入每分钟 15,000 次的 REST 限额。</li>
 * </ul>
 * 客户端用微软官方的 SignalR Java 客户端（{@code com.microsoft.signalr}，MIT）。它没有自动重连，这里自己做：断开后按
 * {@code reconnect-initial} 起每次翻倍、最长 {@code reconnect-max} 重连。tick 带 {@code stale=true} 时不当新价用，交给
 * {@link QuoteSink#onStale}（路由把这个品种暂停开仓、尽快切备源）。
 */
public class BiquoteFeed implements QuoteFeed {

  public static final String NAME = "biquote";
  public static final String CHANNEL = "hub";

  private static final Logger log = LoggerFactory.getLogger(BiquoteFeed.class);

  /** ReceiveTick 的 tick（Gson 按字段名填，没有的字段为空） */
  public static class Tick {
    public String symbol;
    public BigDecimal bid;
    public BigDecimal ask;
    public Boolean stale;
    public Double quoteAgeSeconds;
    public String timestamp;
  }

  /**
   * 11/30：每次 Subscribe 之后服务器推一次 ReceiveSubscriptionState（llms.txt：state = open / closed / unknown）。
   * unknown = biquote 没有这个代码（写错了，或者它不提供）：写一条警告日志，代码配错了一眼能看到
   */
  public static class SubscriptionState {
    public String symbol;
    public String state;
    public Double quoteAgeSeconds;
    public Boolean seeded;
  }

  private volatile List<String> unknownCodes = List.of();

  private final QuoteFeedsProperties props;
  private final List<String> codes;
  private final QuoteSink sink;
  private final Counter quotes;
  private final ScheduledExecutorService scheduler;
  private final Set<String> staleCodes = ConcurrentHashMap.newKeySet();
  private volatile HubConnection hub;
  private volatile State state = State.DISCONNECTED;
  private volatile Instant connectedSince;
  private volatile Instant lastMessageAt;
  private volatile Instant lastQuoteAt;
  private volatile String lastError;
  private volatile long reconnects;
  private volatile int failures;
  private volatile boolean stopped;
  /** 订阅的品种现在有没有开市的（"连着但不推"只在开市时算） */
  private final java.util.function.Predicate<Instant> anyOpen;

  public BiquoteFeed(QuoteFeedsProperties props, Map<String, List<String>> codesByChannel, QuoteSink sink, MeterRegistry metrics) {
    this(props, codesByChannel, sink, metrics, now -> true);
  }

  public BiquoteFeed(QuoteFeedsProperties props, Map<String, List<String>> codesByChannel, QuoteSink sink, MeterRegistry metrics,
      java.util.function.Predicate<Instant> anyOpen) {
    this.anyOpen = anyOpen;
    this.props = props;
    this.codes = codesByChannel.values().stream().flatMap(List::stream).map(c -> c.toUpperCase(Locale.ROOT)).distinct().sorted().toList();
    this.sink = sink;
    this.quotes = Counter.builder("fx.quote.feed.quotes").description("报价源解析出的买卖价条数").tag("feed", NAME).register(metrics);
    this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
      Thread t = new Thread(r, "quote-feed-" + NAME);
      t.setDaemon(true);
      return t;
    });
  }

  @Override
  public String name() {
    return NAME;
  }

  @Override
  public void start() {
    if (codes.isEmpty()) return;
    scheduler.execute(this::connect);
    long every = Math.max(50, Math.min(1000, props.biquote().silentReconnectAfter().toMillis() / 3));
    scheduler.scheduleWithFixedDelay(this::checkSilent, every, every, TimeUnit.MILLISECONDS);
  }

  /**
   * "连着但不推"（审查 🟡2）：连接状态是已连接，订阅的品种有开市的，却超过 silent-reconnect-after 没收到任何 tick
   * → 主动断开，按正常的重连流程重连并重新订阅
   */
  private void checkSilent() {
    try {
      HubConnection h = hub;
      if (stopped || h == null || state != State.CONNECTED) return;
      Instant now = Instant.now();
      Instant last = lastMessageAt == null || (connectedSince != null && connectedSince.isAfter(lastMessageAt)) ? connectedSince : lastMessageAt;
      if (last == null || Duration.between(last, now).compareTo(props.biquote().silentReconnectAfter()) <= 0) return;
      if (!anyOpen.test(now)) return;
      log.warn("报价源 biquote 连着但 {} 秒没有推送，主动断开重连", Duration.between(last, now).toSeconds());
      lastError = "连着但超过 " + props.biquote().silentReconnectAfter().toSeconds() + " 秒没有推送，主动重连";
      state = State.DISCONNECTED;
      hub = null; // 让 onClosed 不再重复安排重连
      try {
        h.stop();
      } catch (RuntimeException ignored) {
        // 断开时不管
      }
      scheduleReconnect();
    } catch (RuntimeException e) {
      log.warn("检查 biquote 推送失败：{}", e.toString());
    }
  }

  private void connect() {
    if (stopped) return;
    state = State.CONNECTING;
    HubConnection h = HubConnectionBuilder.create(props.biquote().hubUrl()).withTransport(TransportEnum.WEBSOCKETS)
        .shouldSkipNegotiate(props.biquote().skipNegotiation()).build();
    h.on("ReceiveTick", this::tick, Tick.class);
    h.on("ReceiveSubscriptionState", this::subscriptionState, SubscriptionState[].class);
    h.onClosed(e -> {
      if (hub != h) return;
      state = State.DISCONNECTED;
      lastError = e == null ? "连接被关闭" : e.toString();
      scheduleReconnect();
    });
    hub = h;
    try {
      h.start().blockingAwait(15, TimeUnit.SECONDS);
      if (h.getConnectionState() != HubConnectionState.CONNECTED) throw new IllegalStateException("15 秒内没连上");
      // 订阅不会跟着重连恢复：每次连上都重新订阅
      h.send("Subscribe", (Object) codes.toArray(new String[0]));
      state = State.CONNECTED;
      connectedSince = Instant.now();
      log.info("报价源 biquote 已连接，订阅 {} 个品种", codes.size());
    } catch (RuntimeException e) {
      state = State.DISCONNECTED;
      lastError = e.toString();
      log.warn("报价源 biquote 连接失败：{}", e.toString());
      try {
        h.stop();
      } catch (RuntimeException ignored) {
        // 本来就没连上
      }
      scheduleReconnect();
    }
  }

  private void scheduleReconnect() {
    if (stopped) return;
    int n = Math.min(failures++, 16);
    long ms = Math.min(props.reconnectInitial().toMillis() << n, props.reconnectMax().toMillis());
    reconnects++;
    try {
      scheduler.schedule(this::connect, ms, TimeUnit.MILLISECONDS);
    } catch (java.util.concurrent.RejectedExecutionException ignored) {
      // 已经停了
    }
  }

  void tick(Tick t) {
    lastMessageAt = Instant.now();
    if (t == null || t.symbol == null) return;
    failures = 0;
    String code = t.symbol.strip().toUpperCase(Locale.ROOT);
    if (Boolean.TRUE.equals(t.stale)) {
      if (staleCodes.add(code)) sink.onStale(NAME, code, true);
      return;
    }
    if (t.bid == null || t.ask == null || t.bid.signum() <= 0 || t.ask.signum() <= 0) return;
    if (staleCodes.remove(code)) sink.onStale(NAME, code, false);
    lastQuoteAt = Instant.now();
    quotes.increment();
    sink.onQuote(NAME, code, t.bid, t.ask, time(t.timestamp));
  }

  void subscriptionState(SubscriptionState[] states) {
    if (states == null) return;
    List<String> unknown = new java.util.ArrayList<>();
    int open = 0;
    for (SubscriptionState st : states) {
      if (st == null || st.symbol == null) continue;
      if ("unknown".equalsIgnoreCase(st.state)) unknown.add(st.symbol);
      else if ("open".equalsIgnoreCase(st.state)) open++;
    }
    unknownCodes = List.copyOf(unknown);
    if (!unknown.isEmpty()) log.warn("biquote 不认识这些代码（没有这个品种或代码写错了），收不到报价：{}", unknown);
    log.info("biquote 订阅状态：{} 个代码，开市 {} 个，不认识 {} 个", states.length, open, unknown.size());
  }

  /** 上一次订阅时 biquote 说"不认识"的代码 */
  List<String> unknownCodes() {
    return unknownCodes;
  }

  static Instant time(String ts) {
    if (ts == null || ts.isBlank()) return null;
    try {
      return OffsetDateTime.parse(ts).toInstant();
    } catch (RuntimeException e) {
      try {
        return java.time.LocalDateTime.parse(ts).toInstant(java.time.ZoneOffset.UTC); // 没写时区时按 UTC（文档写的是 UTC）
      } catch (RuntimeException e2) {
        return null; // 解析不了用收到的时间
      }
    }
  }

  @Override
  public void close() {
    stopped = true;
    HubConnection h = hub;
    if (h != null) {
      try {
        h.stop().blockingAwait(5, TimeUnit.SECONDS);
      } catch (RuntimeException ignored) {
        // 关闭时不管
      }
    }
    scheduler.shutdownNow();
  }

  @Override
  public List<ChannelStatus> status() {
    if (codes.isEmpty()) return List.of();
    return List.of(new ChannelStatus(CHANNEL, state, codes.size(), connectedSince, lastMessageAt, reconnects, lastError));
  }

  @Override
  public Instant lastQuoteAt() {
    return lastQuoteAt;
  }

  /** 正在被 biquote 标成过期的代码（测试用） */
  Set<String> staleCodes() {
    return Set.copyOf(staleCodes);
  }

}
