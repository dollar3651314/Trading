package app.quote.feed;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 真实报价源（quote.yml 的 quote.feeds，内部文档）。token 只从环境变量来，空 = 不用这家。
 *
 * @param primary AllTick、iTick 之间谁在前（alltick / itick）：每个品种的映射里这两家按它对调，其他报价源（币安）的位置按映射里写的不动
 *     （所以 10 个加密货币始终是"币安、AllTick、iTick"或"币安、iTick、AllTick"）
 * @param failoverAfter 主源这个品种多久没报价就切到备源
 * @param failbackAfter 主源重新连续报价多久后切回主源
 * @param maxDeviation 两家中间价的最大偏差（比例，0.005 = 0.5%），超过时这个品种暂停开仓（平仓、止盈止损、强平照常，用主源价格）
 * @param crossCheckMaxAge 两家的报价都在这个时间以内才做交叉校验
 * @param usdtUsdRate USDT 计价的映射（代码以 USDT 结尾）乘的系数；负责人 2026-10-17 确认 USDT 按 1:1 当 USD
 * @param silenceAlert 开市时一家报价源多久没给任何报价算告警（quote.alltick / quote.itick）
 * @param reconnectInitial 断线重连的第一次等待时间，之后每次翻倍
 * @param reconnectMax 断线重连的最长等待时间
 * @param idleTimeout 一条连接多久没收到任何消息（含心跳回应）就断开重连
 * @param binance 币安公开行情（不需要 token，用启用开关，内部文档 第 12 节）
 * @param biquote biquote（11/30 Amos 批准的报价源路由：外汇唯一源、黄金主源、加密货币备源；免费、不要 Key，SignalR hub）
 * @param policies 按品种类别 / 品种的保护参数（11/30 安全措施：过期暂停开仓、偏差时切备源还是暂停、偏差阈值）
 * @param references 只做粗校验的参考价（例如 EURUSD 对币安 EURUSDT）：偏差太大告警并暂停开仓，不当备源
 * @param routes 品种 → [主源, 备源, 第三候补] 映射，每项写成 "报价源:连接:代码"，例如 "alltick:fx:EURUSD"、"itick:forex:EURUSD$GB"、
 *     "binance:spot:BTCUSDT"；{@link QuoteRouter} 只用排在最前面的两个可用的源（没配 token / 没打开开关的跳过）
 */
@ConfigurationProperties(prefix = "quote.feeds")
public record QuoteFeedsProperties(String primary, Duration failoverAfter, Duration failbackAfter, BigDecimal maxDeviation, Duration crossCheckMaxAge,
    BigDecimal usdtUsdRate, Duration silenceAlert, Duration reconnectInitial, Duration reconnectMax, Duration idleTimeout, AllTick alltick, ITick itick,
    Binance binance, Map<String, List<String>> routes, Biquote biquote, Policies policies, List<ReferenceCheck> references) {

  /**
   * AllTick。
   *
   * @param fxUrl 外汇、贵金属、原油、CFD 指数、加密货币的地址（token 由程序加在 URL 参数里）
   * @param stockUrl 美股的地址
   * @param heartbeat 心跳间隔（文档要求每 10 秒）
   * @param channelGap 两条连接之间的请求至少隔多久（文档要求 3 秒）
   */
  public record AllTick(String token, String fxUrl, String stockUrl, Duration heartbeat, Duration channelGap) {
    public AllTick {
      token = token == null ? "" : token.strip();
      fxUrl = blank(fxUrl) ? "wss://quote.alltick.co/quote-b-ws-api" : fxUrl.strip();
      stockUrl = blank(stockUrl) ? "wss://quote.alltick.co/quote-stock-b-ws-api" : stockUrl.strip();
      heartbeat = heartbeat == null ? Duration.ofSeconds(10) : heartbeat;
      channelGap = channelGap == null ? Duration.ofSeconds(3) : channelGap;
    }
  }

  /**
   * iTick。
   *
   * @param url 地址前缀，后面接 /forex、/indices、/crypto、/stock（token 放在请求头）
   * @param heartbeat 心跳间隔（文档要求至少每 30 秒）
   */
  public record ITick(String token, String url, Duration heartbeat) {
    public ITick {
      token = token == null ? "" : token.strip();
      url = blank(url) ? "wss://api.itick.org" : stripSlash(url.strip());
      heartbeat = heartbeat == null ? Duration.ofSeconds(20) : heartbeat;
    }
  }

  /**
   * 币安公开行情（内部文档 第 12 节）。公开行情不需要 API Key，所以没有 token，用 {@code enabled} 开关；
   * <b>默认关闭</b>：不改变现有环境的行为，也避开条款风险（币安公开数据是非商业许可），由 负责人 决定何时打开。
   *
   * @param enabled 现货（{@code spot} 连接）开关，{@code FX_QUOTE_BINANCE_ENABLED}
   * @param spotUrl 现货 WebSocket 地址（只读行情专用域名，美国也能连），后面自动接 {@code /stream?streams=…}
   * @param futuresEnabled USDⓈ-M 永续（{@code futures} 连接）开关，代码默认关闭；同时要求 {@code enabled}。11/30 Amos「黄金接币安」起
   *     黄金 XAUUSD、白银 XAGUSD 用它当主源（XAUUSDT / XAGUSDT），部署配置默认打开（原来 2026-10-17 的决定是不用；原油、美股仍不用）
   * @param futuresUrl 永续 WebSocket 地址（bookTicker 走 {@code /public} 路由），后面自动接 {@code /stream?streams=…}
   * @param heartbeat 多久发一次 {@code LIST_SUBSCRIPTIONS} 确认连接活着（现货每条连接每秒最多 5 条客户端消息，30 秒一次远低于上限）
   * @param maxStreamsPerConnection 一条连接最多订阅几个流（官方上限 1024，留余量也让 URL 不太长），超过就分成多条连接
   * @param maxConnectionAge 一条连接用多久后主动换新连接（官方：一条连接只保持 24 小时，到点服务器会断开），默认 23 小时
   */
  public record Binance(boolean enabled, String spotUrl, boolean futuresEnabled, String futuresUrl, Duration heartbeat, int maxStreamsPerConnection,
      Duration maxConnectionAge) {
    public Binance {
      spotUrl = blank(spotUrl) ? "wss://data-stream.binance.vision" : stripSlash(spotUrl.strip());
      futuresUrl = blank(futuresUrl) ? "wss://fstream.binance.com/public" : stripSlash(futuresUrl.strip());
      heartbeat = heartbeat == null ? Duration.ofSeconds(30) : heartbeat;
      maxStreamsPerConnection = maxStreamsPerConnection <= 0 ? 200 : Math.min(maxStreamsPerConnection, 1024);
      maxConnectionAge = maxConnectionAge == null ? Duration.ofHours(23) : maxConnectionAge;
    }

    /** 全部默认（关闭） */
    public static Binance off() {
      return new Binance(false, null, false, null, null, 0, null);
    }
  }

  /**
   * biquote（11/30）：免费、不要 Key；实时是 SignalR hub（{@code Subscribe(string[])}、{@code ReceiveTick(tick)}，重连后要重新订阅）。
   * 条款允许商用和给用户看，<b>不允许转发原始报价</b>：报价服务的对外接口（8085）不给 biquote 报价的品种（见 {@link QuoteRouter#NO_REDISTRIBUTION}）。
   *
   * @param enabled 开关 {@code FX_QUOTE_BIQUOTE_ENABLED}（代码默认关，部署配置默认开）
   * @param hubUrl hub 地址
   * @param skipNegotiation 跳过 negotiate 直接连 WebSocket（测试用假服务器时打开；正式环境走正常的 negotiate）
   * @param silentReconnectAfter "连着但不推"：订阅的品种有开市的、却这么久没有收到任何 tick → 主动断开、重连、重新订阅（默认 15 秒，审查 🟡2）
   */
  public record Biquote(boolean enabled, String hubUrl, boolean skipNegotiation, Duration silentReconnectAfter) {
    public Biquote {
      hubUrl = blank(hubUrl) ? "https://biquote.io/hubs/tick" : stripSlash(hubUrl.strip());
      silentReconnectAfter = silentReconnectAfter == null || !silentReconnectAfter.isPositive() ? Duration.ofSeconds(15) : silentReconnectAfter;
    }

    public static Biquote off() {
      return new Biquote(false, null, false, null);
    }
  }

  /**
   * 一类（或一个）品种的保护参数；为空的项用上一级（品种 → 类别 → 默认）。
   *
   * @param stalePauseAfter 正在用的源这个品种多久没有新报价就暂停开仓（平仓照常；有备源的再到 failoverAfter 切备源）；0 = 不单独暂停（只靠质量守卫的 stale-after）
   * @param failoverAfter 主源这个品种多久没报价切备源（覆盖全局的 failover-after）
   * @param maxDeviation 主备两家中间价的最大偏差（覆盖全局的 max-deviation）
   * @param onDeviation 超过偏差时：pause（暂停开仓、固定用主源，原来的做法）或 switch（切到备源并告警）
   * @param switchBackDeviation switch 策略切回主源的阈值（审查 🔴1：回差带）：偏差要低于它、并且主源有新价，连续满 failback-after 才切回；
   *     为空时用 maxDeviation 的一半
   * @param frozenPauseAfter 价格冻结：开市时正在用的源的买卖价这么久一点没变 → 当作过期，暂停开仓（审查 🟡3）；为空或 0 = 不检查
   */
  public record Policy(Duration stalePauseAfter, Duration failoverAfter, BigDecimal maxDeviation, String onDeviation, BigDecimal switchBackDeviation,
      Duration frozenPauseAfter) {
    public Policy {
      if (onDeviation != null && !onDeviation.isBlank() && !"pause".equalsIgnoreCase(onDeviation.strip()) && !"switch".equalsIgnoreCase(onDeviation.strip())) {
        throw new IllegalArgumentException("quote.feeds.policies 的 on-deviation 只能是 pause 或 switch，现在是 " + onDeviation);
      }
      onDeviation = onDeviation == null || onDeviation.isBlank() ? null : onDeviation.strip().toLowerCase(Locale.ROOT);
    }

    Policy or(Policy p) {
      if (p == null) return this;
      return new Policy(stalePauseAfter != null ? stalePauseAfter : p.stalePauseAfter, failoverAfter != null ? failoverAfter : p.failoverAfter,
          maxDeviation != null ? maxDeviation : p.maxDeviation, onDeviation != null ? onDeviation : p.onDeviation,
          switchBackDeviation != null ? switchBackDeviation : p.switchBackDeviation, frozenPauseAfter != null ? frozenPauseAfter : p.frozenPauseAfter);
    }

    public boolean switchOnDeviation() {
      return "switch".equalsIgnoreCase(onDeviation);
    }

    /** 切回主源的偏差阈值（回差带的下沿） */
    public BigDecimal switchBack() {
      return switchBackDeviation != null ? switchBackDeviation : maxDeviation.divide(BigDecimal.TWO);
    }
  }

  /** 保护参数：categories 按品种类别（fx、metal、crypto…），symbols 按品种，优先级 品种 > 类别 > 全局 */
  public record Policies(Map<String, Policy> categories, Map<String, Policy> symbols) {
    public Policies {
      categories = norm(categories, false);
      symbols = norm(symbols, true);
    }

    private static Map<String, Policy> norm(Map<String, Policy> m, boolean upper) {
      Map<String, Policy> out = new LinkedHashMap<>();
      if (m != null) m.forEach((k, v) -> out.put(upper ? k.strip().toUpperCase(Locale.ROOT) : k.strip().toLowerCase(Locale.ROOT), v));
      return Map.copyOf(out);
    }
  }

  /**
   * 参考价粗校验（11/30 安全措施 2）：品种的中间价和参考源对比，偏差超过 maxDeviation 告警并暂停开仓；参考源不当备源、不进交易链路。
   *
   * @param symbol 平台品种，例如 EURUSD
   * @param source "报价源:连接:代码"，例如 binance:spot:EURUSDT
   */
  public record ReferenceCheck(String symbol, String source, BigDecimal maxDeviation) {}

  /** 这个品种的保护参数（品种 > 类别 > 全局默认） */
  public Policy policy(String symbol, String category) {
    Policy base = new Policy(Duration.ZERO, failoverAfter, maxDeviation, "pause", null, Duration.ZERO);
    Policy c = category == null ? null : policies.categories().get(category.toLowerCase(Locale.ROOT));
    Policy s = policies.symbols().get(symbol.toUpperCase(Locale.ROOT));
    return (s == null ? (c == null ? base : c.or(base)) : s.or(c == null ? base : c.or(base)));
  }

  /** 映射里的一项 */
  public record Route(String feed, String channel, String code) {

    /** 解析 "报价源:连接:代码"（代码里可以有 $ 和 .，不能有冒号） */
    static Route parse(String symbol, String s) {
      String[] p = s == null ? new String[0] : s.strip().split(":");
      if (p.length != 3 || p[0].isBlank() || p[1].isBlank() || p[2].isBlank()) {
        throw new IllegalArgumentException("quote.feeds.routes." + symbol + " 的 \"" + s + "\" 格式不对，应为 报价源:连接:代码");
      }
      return new Route(p[0].strip().toLowerCase(Locale.ROOT), p[1].strip().toLowerCase(Locale.ROOT), p[2].strip());
    }
  }

  /** 有两个构造方法时，配置绑定要明确用这一个（完整参数） */
  @org.springframework.boot.context.properties.bind.ConstructorBinding
  public QuoteFeedsProperties {
    primary = blank(primary) ? AllTickFeed.NAME : primary.strip().toLowerCase(Locale.ROOT);
    failoverAfter = failoverAfter == null ? Duration.ofSeconds(10) : failoverAfter;
    failbackAfter = failbackAfter == null ? Duration.ofSeconds(30) : failbackAfter;
    maxDeviation = maxDeviation == null ? new BigDecimal("0.005") : maxDeviation;
    crossCheckMaxAge = crossCheckMaxAge == null ? Duration.ofSeconds(5) : crossCheckMaxAge;
    usdtUsdRate = usdtUsdRate == null || usdtUsdRate.signum() <= 0 ? BigDecimal.ONE : usdtUsdRate;
    silenceAlert = silenceAlert == null ? Duration.ofSeconds(60) : silenceAlert;
    reconnectInitial = reconnectInitial == null ? Duration.ofSeconds(1) : reconnectInitial;
    reconnectMax = reconnectMax == null ? Duration.ofSeconds(60) : reconnectMax;
    idleTimeout = idleTimeout == null ? Duration.ofSeconds(60) : idleTimeout;
    alltick = alltick == null ? new AllTick(null, null, null, null, null) : alltick;
    itick = itick == null ? new ITick(null, null, null) : itick;
    binance = binance == null ? Binance.off() : binance;
    routes = routes == null ? Map.of() : Map.copyOf(routes);
    biquote = biquote == null ? Biquote.off() : biquote;
    policies = policies == null ? new Policies(null, null) : policies;
    references = references == null ? List.of() : List.copyOf(references);
  }

  /** 原来的参数（没有 biquote、保护参数、参考价）：测试和老代码用 */
  public QuoteFeedsProperties(String primary, Duration failoverAfter, Duration failbackAfter, BigDecimal maxDeviation, Duration crossCheckMaxAge,
      BigDecimal usdtUsdRate, Duration silenceAlert, Duration reconnectInitial, Duration reconnectMax, Duration idleTimeout, AllTick alltick, ITick itick,
      Binance binance, Map<String, List<String>> routes) {
    this(primary, failoverAfter, failbackAfter, maxDeviation, crossCheckMaxAge, usdtUsdRate, silenceAlert, reconnectInitial, reconnectMax, idleTimeout, alltick,
        itick, binance, routes, null, null, null);
  }

  /** 这家报价源能用没有：AllTick、iTick 看有没有 token，币安、biquote 看启用开关 */
  public boolean configured(String feed) {
    return switch (feed) {
      case AllTickFeed.NAME -> !alltick.token().isEmpty();
      case ITickFeed.NAME -> !itick.token().isEmpty();
      case BinanceFeed.NAME -> binance.enabled();
      case BiquoteFeed.NAME -> biquote.enabled();
      default -> false;
    };
  }

  /** 映射里的这一项能用没有：报价源能用；币安永续还要单独打开 {@code futures-enabled} */
  public boolean usable(Route r) {
    if (!configured(r.feed())) return false;
    return !(BinanceFeed.NAME.equals(r.feed()) && BinanceFeed.FUTURES.equals(r.channel())) || binance.futuresEnabled();
  }

  /**
   * 每个品种的映射（AllTick、iTick 之间按 {@link #primary} 排先后，其他报价源按写的位置）；格式不对时抛异常（启动失败，避免配错了却悄悄没有报价）。
   * 没配 token、没打开开关的报价源也在里面（由 {@link QuoteRouter} 用 {@link #usable} 过滤）。
   */
  public Map<String, List<Route>> parsedRoutes() {
    Map<String, List<Route>> out = new LinkedHashMap<>();
    routes.forEach((symbol, list) -> {
      List<Route> rs = new ArrayList<>();
      for (String s : list == null ? List.<String>of() : list) {
        Route r = Route.parse(symbol, s);
        if (rs.stream().anyMatch(x -> x.feed().equals(r.feed()))) {
          throw new IllegalArgumentException("quote.feeds.routes." + symbol + " 里 " + r.feed() + " 出现了两次");
        }
        rs.add(r);
      }
      out.put(symbol.strip().toUpperCase(Locale.ROOT), List.copyOf(swapPrimary(rs)));
    });
    return out;
  }

  /** AllTick、iTick 两家之间按 {@link #primary} 排先后（只在它们原来的位置之间对调），其他报价源的位置不动 */
  private List<Route> swapPrimary(List<Route> rs) {
    List<Integer> pos = new ArrayList<>();
    List<Route> pair = new ArrayList<>();
    for (int i = 0; i < rs.size(); i++) {
      String f = rs.get(i).feed();
      if (f.equals(AllTickFeed.NAME) || f.equals(ITickFeed.NAME)) {
        pos.add(i);
        pair.add(rs.get(i));
      }
    }
    pair.sort((a, b) -> Boolean.compare(!a.feed().equals(primary), !b.feed().equals(primary)));
    for (int i = 0; i < pos.size(); i++) rs.set(pos.get(i), pair.get(i));
    return rs;
  }

  private static boolean blank(String s) {
    return s == null || s.isBlank();
  }

  private static String stripSlash(String s) {
    return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
  }
}
