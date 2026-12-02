package app.trading.admin.ops;

import app.trading.account.api.CustomerAdminApi;
import app.trading.admin.security.AdminContext;
import app.trading.admin.security.Audit;
import app.trading.common.config.ConfigKey;
import app.trading.common.config.SystemConfig;
import app.trading.common.error.ValidationException;
import app.trading.trading.api.TradingAdminApi;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 按金额的风控（12/01 Amos 批"全部按建议"，技术方案第 5、7、9 节；客户看不到）：
 * <ul>
 *   <li>穿仓金额：当日合计，近 {@value #SUMMARY_DAYS} 天按天、按品种、按客户；</li>
 *   <li>对敲配对：两个客户在 {@code risk.pairWindowMinutes}（1～60）分钟内开了同品种、反方向的按金额仓位，并且两人之间有关联
 *       （下单 IP 同一网段（IPv4 /24、IPv6 /64）、用过同一台网页设备、已通过的 KYC 证件相同）。风控页看近 {@value #PAIR_DAYS} 天，
 *       提现审核页看这个客户近 {@value #WITHDRAW_PAIR_DAYS} 天；只是标记，不拦截。候选在库里先筛（最多 {@value #PAIR_LIMIT} 对）。
 *       <b>IP 只在能代表客户的时候才算</b>（PR #88 审查）：Nginx 没开真实 IP（{@code trading.risk.real-ip-header} = off，生产默认）时不按 IP 配对
 *       （看到的都是网关地址）；内网、本机、Docker、链路本地、运营商级 NAT 地址不算；同一网段在候选里出现超过 {@value #CROWDED_PREFIX_USERS} 个客户
 *       （公共出口、网关）也不算；</li>
 *   <li>设置：穿仓告警线、按金额自动暂停开关（默认关）和阈值、配对时间窗口（高危，要填原因，写审计）。</li>
 * </ul>
 * 条款里"对冲套利的盈利可以撤销"的对外文案等 Amos 定，这里不出现任何给客户看的文字。
 */
@Service
class AmountRiskOps {

  static final int SUMMARY_DAYS = 7;
  static final int PAIR_DAYS = 7;
  static final int WITHDRAW_PAIR_DAYS = 30;
  /** 每组最多列几行（按品种、按客户） */
  static final int GROUP_LIMIT = 20;
  /** 配对最多列几对（最新的在前） */
  static final int MAX_PAIRS = 200;
  /** 库里取候选最多几对 */
  static final int PAIR_LIMIT = 1000;
  /** 同一网段超过这么多个客户：当成公共出口，不按 IP 配对 */
  static final int CROWDED_PREFIX_USERS = 5;
  /** 查客户信息时一次最多带多少个客户号 */
  static final int CHUNK = 500;

  /** 关联方式：同一 IP 段、同一网页设备、同一 KYC 证件 */
  static final String LINK_IP = "ip";
  static final String LINK_DEVICE = "device";
  static final String LINK_KYC = "kyc";

  record Settings(String shortfallAlertUsd, boolean autoPause, String pauseShortfallUsd, int pairWindowMinutes, String updatedAt) {}

  /** 不传的不改；金额 0 = 不告警 / 不暂停 */
  record SettingsBody(String shortfallAlertUsd, Boolean autoPause, String pauseShortfallUsd, Integer pairWindowMinutes, String reason) {}

  /** 一组合计：key 是日期（yyyy-MM-dd）、品种代码或客户号；name 是客户名（按客户时） */
  record Group(String key, String name, String amount, long count) {}

  /** today：当日全部持仓的穿仓（告警按这个）；todayAmount：其中按金额持仓的（自动暂停按品种算这个）；按天、品种、客户都是全部持仓 */
  record Shortfall(String today, String todayAmount, int days, List<Group> byDay, List<Group> bySymbol, List<Group> byCustomer) {}

  /** 配对的一边：一笔按金额开仓 */
  record Leg(long customerId, String customerName, String positionId, String side, String notional, String margin, String openedAt) {}

  /** links：ip / device / kyc；ipPrefix：同一 IP 段时的网段（例如 203.0.113.*） */
  record PairView(String symbol, Leg a, Leg b, long secondsApart, List<String> links, String ipPrefix) {}

  record Overview(Settings settings, Shortfall shortfall, int pairDays, List<PairView> pairs) {}

  private final TradingAdminApi trading;
  private final CustomerAdminApi customers;
  private final SystemConfig config;
  private final Audit audit;
  private final Clock clock;
  /** Nginx 有没有把真实 IP 传过来（和部署的 TR_REAL_IP_HEADER 一致，off = 没开，看到的是网关地址） */
  private final boolean realIp;

  AmountRiskOps(TradingAdminApi trading, CustomerAdminApi customers, SystemConfig config, Audit audit, Clock clock,
      @org.springframework.beans.factory.annotation.Value("${trading.risk.real-ip-header:off}") String realIpHeader) {
    this.realIp = realIpHeader != null && !realIpHeader.isBlank() && !"off".equalsIgnoreCase(realIpHeader.strip());
    this.trading = trading;
    this.customers = customers;
    this.config = config;
    this.audit = audit;
    this.clock = clock;
  }

  Settings settings() {
    var entries = config.list().stream().filter(e -> e.key() == ConfigKey.RISK_SHORTFALL_ALERT_USD || e.key() == ConfigKey.RISK_AMOUNT_AUTO_PAUSE
        || e.key() == ConfigKey.RISK_AMOUNT_PAUSE_SHORTFALL_USD || e.key() == ConfigKey.RISK_PAIR_WINDOW_MINUTES).toList();
    LocalDateTime last = entries.stream().map(SystemConfig.Entry::updatedAt).filter(Objects::nonNull).max(LocalDateTime::compareTo).orElse(null);
    return new Settings(Ops.money(config.decimal(ConfigKey.RISK_SHORTFALL_ALERT_USD, BigDecimal.ZERO)),
        "true".equals(config.text(ConfigKey.RISK_AMOUNT_AUTO_PAUSE, "false").strip()),
        Ops.money(config.decimal(ConfigKey.RISK_AMOUNT_PAUSE_SHORTFALL_USD, BigDecimal.ZERO)), windowMinutes(), Ops.time(last));
  }

  int windowMinutes() {
    return Math.max(1, config.integer(ConfigKey.RISK_PAIR_WINDOW_MINUTES, 10));
  }

  @Transactional(readOnly = true)
  Overview overview() {
    return new Overview(settings(), shortfall(), PAIR_DAYS, pairs(LocalDateTime.now(clock).minusDays(PAIR_DAYS), null));
  }

  /** 提现审核：这个客户近 {@value #WITHDRAW_PAIR_DAYS} 天的配对 */
  @Transactional(readOnly = true)
  List<PairView> pairsOf(long userId) {
    return pairs(LocalDateTime.now(clock).minusDays(WITHDRAW_PAIR_DAYS), userId);
  }

  private Shortfall shortfall() {
    LocalDateTime since = LocalDate.now(clock).minusDays(SUMMARY_DAYS - 1L).atStartOfDay();
    TradingAdminApi.ShortfallSummary s = trading.shortfall(since, GROUP_LIMIT);
    Map<Long, CustomerAdminApi.Customer> cs = customers.customers(s.byUser().stream().map(g -> Long.parseLong(g.key())).toList());
    List<Group> byUser = s.byUser().stream().map(g -> {
      var c = cs.get(Long.parseLong(g.key()));
      return new Group(g.key(), c == null ? null : c.name(), Ops.money(g.amount()), g.count());
    }).toList();
    return new Shortfall(Ops.money(s.today()), Ops.money(s.todayAmount()), SUMMARY_DAYS, groups(s.byDay()), groups(s.bySymbol()), byUser);
  }

  private static List<Group> groups(List<TradingAdminApi.ShortfallGroup> gs) {
    return gs.stream().map(g -> new Group(g.key(), null, Ops.money(g.amount()), g.count())).toList();
  }

  /** from 起（先开的那笔）的配对；focus 为空 = 全部客户，否则至少一边是这个客户 */
  List<PairView> pairs(LocalDateTime from, Long focus) {
    List<TradingAdminApi.AmountPair> cands = trading.amountPairs(from, Duration.ofMinutes(windowMinutes()), focus, PAIR_LIMIT);
    if (cands.isEmpty()) return List.of();
    Set<Long> users = new HashSet<>();
    for (var c : cands) {
      users.add(c.a().userId());
      users.add(c.b().userId());
    }
    Map<Long, String> docs = new HashMap<>();
    Map<Long, Set<String>> devices = new HashMap<>();
    for (List<Long> part : chunks(users)) {
      docs.putAll(customers.approvedDocs(part));
      devices.putAll(customers.deviceHashes(part));
    }
    Set<String> usable = usablePrefixes(cands, realIp);
    List<TradingAdminApi.AmountPair> linked = new ArrayList<>();
    for (var c : cands) if (!links(c, docs, devices, usable).isEmpty()) linked.add(c);
    // 最新的在前（库里已经排好），最多 MAX_PAIRS 对
    List<TradingAdminApi.AmountPair> shown = linked.size() > MAX_PAIRS ? linked.subList(0, MAX_PAIRS) : linked;
    Set<Long> shownUsers = new HashSet<>();
    for (var c : shown) {
      shownUsers.add(c.a().userId());
      shownUsers.add(c.b().userId());
    }
    Map<Long, CustomerAdminApi.Customer> cs = new HashMap<>();
    for (List<Long> part : chunks(shownUsers)) cs.putAll(customers.customers(part));
    List<PairView> out = new ArrayList<>();
    for (var c : shown) {
      List<String> ls = links(c, docs, devices, usable);
      String prefix = ls.contains(LINK_IP) ? ipPrefix(c.a().clientIp()) : null;
      out.add(new PairView(c.a().symbol(), leg(c.a(), cs), leg(c.b(), cs), Duration.between(c.a().openedAt(), c.b().openedAt()).abs().toSeconds(), ls, prefix));
    }
    return out;
  }

  static List<List<Long>> chunks(Collection<Long> ids) {
    List<Long> all = new ArrayList<>(ids);
    List<List<Long>> out = new ArrayList<>();
    for (int i = 0; i < all.size(); i += CHUNK) out.add(all.subList(i, Math.min(all.size(), i + CHUNK)));
    return out;
  }

  /**
   * 能用来配对的 IP 网段：没开真实 IP 时一个都没有；否则是候选里出现的公网网段，去掉客户超过 {@value #CROWDED_PREFIX_USERS} 个的（公共出口、网关）
   */
  static Set<String> usablePrefixes(List<TradingAdminApi.AmountPair> cands, boolean realIp) {
    if (!realIp) return Set.of();
    Map<String, Set<Long>> byPrefix = new HashMap<>();
    for (var c : cands) {
      for (var o : List.of(c.a(), c.b())) {
        String p = ipPrefix(o.clientIp());
        if (p != null) byPrefix.computeIfAbsent(p, k -> new HashSet<>()).add(o.userId());
      }
    }
    Set<String> out = new HashSet<>();
    byPrefix.forEach((p, us) -> {
      if (us.size() <= CROWDED_PREFIX_USERS) out.add(p);
    });
    return out;
  }

  private static Leg leg(TradingAdminApi.AmountOpen o, Map<Long, CustomerAdminApi.Customer> cs) {
    var c = cs.get(o.userId());
    return new Leg(o.userId(), c == null ? null : c.name(), String.valueOf(o.positionNo()), o.side().toLowerCase(), Ops.money(round(o.notional())),
        Ops.money(round(o.margin())), Ops.time(o.openedAt()));
  }

  private static BigDecimal round(BigDecimal v) {
    return v == null ? null : v.setScale(2, RoundingMode.HALF_UP);
  }

  /** 两笔之间的关联：ip（同一网段）、device（用过同一台网页设备）、kyc（已通过的证件相同） */
  static List<String> links(TradingAdminApi.AmountPair c, Map<Long, String> docs, Map<Long, Set<String>> devices, Set<String> usablePrefixes) {
    List<String> out = new ArrayList<>();
    String pa = ipPrefix(c.a().clientIp());
    if (pa != null && usablePrefixes.contains(pa) && pa.equals(ipPrefix(c.b().clientIp()))) out.add(LINK_IP);
    Set<String> da = devices.getOrDefault(c.a().userId(), Set.of());
    Set<String> db = devices.getOrDefault(c.b().userId(), Set.of());
    if (da.stream().anyMatch(db::contains)) out.add(LINK_DEVICE);
    String ka = docs.get(c.a().userId());
    if (ka != null && ka.equals(docs.get(c.b().userId()))) out.add(LINK_KYC);
    return out;
  }

  /**
   * IP 网段：IPv4 取前 3 段（"203.0.113.*"），IPv6 取前 64 位（"2001:db8:1:2::/64"）。只解析 IP 字面量，不会查 DNS。
   * IPv4 映射的 IPv6 地址（::ffff:a.b.c.d）按 IPv4 算。<b>不能代表客户的地址返回空</b>（PR #88 审查）：本机、内网（10/8、172.16/12（含 Docker）、192.168/16）、
   * 链路本地、运营商级 NAT（100.64/10）、IPv6 本机、唯一本地（fc00::/7）、链路本地。
   */
  static String ipPrefix(String ip) {
    if (ip == null) return null;
    String s = ip.strip();
    boolean v4 = s.matches("\\d{1,3}(\\.\\d{1,3}){3}");
    if (v4) {
      for (String x : s.split("\\.")) if (Integer.parseInt(x) > 255) return null;
    } else if (!s.contains(":") || !s.matches("[0-9A-Fa-f:.]+")) {
      return null;
    }
    InetAddress a;
    try {
      a = InetAddress.getByName(s);
    } catch (UnknownHostException | SecurityException e) {
      return null;
    }
    if (a.isLoopbackAddress() || a.isAnyLocalAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress() || a.isMulticastAddress()) return null;
    byte[] b = a.getAddress();
    if (b.length == 4) {
      if ((b[0] & 0xff) == 100 && (b[1] & 0xc0) == 64) return null;
      return (b[0] & 0xff) + "." + (b[1] & 0xff) + "." + (b[2] & 0xff) + ".*";
    }
    if ((b[0] & 0xfe) == 0xfc) return null;
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < 8; i += 2) {
      if (i > 0) sb.append(':');
      sb.append(Integer.toHexString(((b[i] & 0xff) << 8) | (b[i + 1] & 0xff)));
    }
    return sb.append("::/64").toString();
  }

  /** 改设置（高危，要填原因，写审计）；不传的不改 */
  @Transactional
  Settings updateSettings(AdminContext actor, SettingsBody body) {
    SettingsBody b = body == null ? new SettingsBody(null, null, null, null, null) : body;
    String r = Audit.requireReason(b.reason());
    ValidationException.Collector c = new ValidationException.Collector();
    Map<ConfigKey, String> values = new LinkedHashMap<>();
    if (b.shortfallAlertUsd() != null) put(c, values, ConfigKey.RISK_SHORTFALL_ALERT_USD, "shortfallAlertUsd", b.shortfallAlertUsd());
    if (b.autoPause() != null) values.put(ConfigKey.RISK_AMOUNT_AUTO_PAUSE, String.valueOf(b.autoPause()));
    if (b.pauseShortfallUsd() != null) put(c, values, ConfigKey.RISK_AMOUNT_PAUSE_SHORTFALL_USD, "pauseShortfallUsd", b.pauseShortfallUsd());
    if (b.pairWindowMinutes() != null) put(c, values, ConfigKey.RISK_PAIR_WINDOW_MINUTES, "pairWindowMinutes", String.valueOf(b.pairWindowMinutes()));
    c.throwIfAny();
    Settings before = settings();
    audit.run("risk.amount_settings", "*", true, r, () -> {
      LocalDateTime now = LocalDateTime.now(clock);
      for (var e : values.entrySet()) config.set(e.getKey(), e.getValue(), actor.adminId(), now);
      Settings after = settings();
      return Audit.Change.of(null, auditMap(before), auditMap(after));
    });
    return settings();
  }

  private static void put(ValidationException.Collector c, Map<ConfigKey, String> values, ConfigKey k, String field, String raw) {
    String v = k.normalize(raw).orElse(null);
    // 金额最多 2 位小数
    if (v == null || (k.unit == ConfigKey.Unit.USDT && new BigDecimal(v).scale() > 2)) c.add(field, "invalid");
    else values.put(k, v);
  }

  private static Map<String, Object> auditMap(Settings s) {
    Map<String, Object> m = new HashMap<>();
    m.put("shortfallAlertUsd", s.shortfallAlertUsd());
    m.put("autoPause", s.autoPause());
    m.put("pauseShortfallUsd", s.pauseShortfallUsd());
    m.put("pairWindowMinutes", s.pairWindowMinutes());
    return m;
  }
}
