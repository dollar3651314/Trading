package app.trading.admin.ops;

import app.trading.account.api.CustomerAdminApi;
import app.trading.admin.security.AdminContext;
import app.trading.admin.security.AdminNames;
import app.trading.admin.security.Audit;
import app.trading.common.config.ConfigKey;
import app.trading.common.config.SystemConfig;
import app.trading.common.error.ValidationException;
import app.trading.common.task.TaskService;
import app.trading.common.task.TaskStatus;
import app.trading.market.api.MarketApi;
import app.trading.risk.api.RiskApi;
import app.trading.trading.api.TradingAdminApi;
import app.trading.wallet.api.WalletAdminApi;
import app.trading.wallet.api.WalletReconApi;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 后台仪表盘和交易参数（S16c）。
 * <ul>
 *   <li>"今天"按 UTC；在线客户 = 最近 5 分钟有请求的客户。</li>
 *   <li>平台盈亏 = 今天已实现的：手续费 + 隔夜费收入 − 客户已实现盈亏（对赌模式），不含浮动盈亏。</li>
 *   <li>交易参数只有追保线和追保通知间隔；强平按品种维持保证金率逐仓处理（后台方案 G6），没有账户级强平线。</li>
 * </ul>
 */
@Service
class DashboardOps {

  /** 字段和原型 DashboardStats 一致；tgGateBlocked7d（方案 B）：非 Telegram 打开被拦次数，近 7 天按平台大类 IOS / ANDROID / OTHER */
  record Stats(long todayRegistrations, long onlineCustomers, String todayDeposit, long todayDepositCount, String todayWithdraw, long todayWithdrawCount,
      long openPositions, String platformPnl, String platformNetExposure, String platformThreshold, long pendingKyc, long pendingWithdrawals, long failedTasks,
      long openReconciliations, String updatedAt, Map<String, Long> tgGateBlocked7d) {}

  /** 字段和原型 TradingParams 一致；liquidationLevel 总是空（G6：逐仓，没有账户级强平线） */
  record Params(String marginCallLevel, String liquidationLevel, int marginCallThrottleMinutes, String updatedAt, String updatedBy, String defaultOrderMode) {}

  /** defaultOrderMode（12/01 按金额）：客户端默认的下单方式 lots / amount（全局；品种可以单独设置，在品种页改）；不传不改 */
  record ParamsBody(String marginCallLevel, Integer marginCallThrottleMinutes, String reason, String defaultOrderMode) {}

  private final CustomerAdminApi customers;
  private final TradingAdminApi trading;
  private final WalletAdminApi wallet;
  private final WalletReconApi recon;
  private final RiskApi risk;
  private final TaskService tasks;
  private final SystemConfig config;
  private final AdminNames names;
  private final Audit audit;
  private final Clock clock;
  private final app.trading.common.web.TgGateCounter tgGate;

  DashboardOps(CustomerAdminApi customers, TradingAdminApi trading, WalletAdminApi wallet, WalletReconApi recon, RiskApi risk, TaskService tasks,
      SystemConfig config, AdminNames names, Audit audit, Clock clock, app.trading.common.web.TgGateCounter tgGate) {
    this.tgGate = tgGate;
    this.customers = customers;
    this.trading = trading;
    this.wallet = wallet;
    this.recon = recon;
    this.risk = risk;
    this.tasks = tasks;
    this.config = config;
    this.names = names;
    this.audit = audit;
    this.clock = clock;
  }

  @Transactional(readOnly = true)
  Stats stats() {
    LocalDateTime now = LocalDateTime.now(clock);
    LocalDateTime today = now.toLocalDate().atStartOfDay();
    WalletAdminApi.Bucket dep = wallet.creditedSince(today);
    WalletAdminApi.Bucket wd = wallet.summary(today).completedToday();
    RiskApi.Dashboard r = risk.dashboard();
    return new Stats(customers.registeredSince(today), customers.activeSince(now.minus(Duration.ofMinutes(5))), Ops.money(dep.amount()), dep.count(),
        Ops.money(wd.amount()), wd.count(), trading.openPositionTotal(), Ops.money(trading.platformRealizedSince(today)), Ops.money(r.platformNetUsd()),
        Ops.money(r.platformThreshold()), customers.pendingKyc(), wallet.pendingReview(), tasks.count(null, TaskStatus.FAILED), recon.countIssues("OPEN"),
        clock.instant().toString(), tgGate.lastDays(7));
  }

  @Transactional(readOnly = true)
  Params params() {
    var entries = config.list();
    var level = entries.stream().filter(e -> e.key() == ConfigKey.TRADING_MARGIN_CALL_LEVEL).findFirst().orElseThrow();
    var throttle = entries.stream().filter(e -> e.key() == ConfigKey.NOTIFY_MARGIN_CALL_THROTTLE_MINUTES).findFirst().orElseThrow();
    var mode = entries.stream().filter(e -> e.key() == ConfigKey.TRADING_DEFAULT_ORDER_MODE).findFirst().orElse(null);
    // 几项里最后改的那一项的时间和人
    var last = level.updatedAt() == null || (throttle.updatedAt() != null && throttle.updatedAt().isAfter(level.updatedAt())) ? throttle : level;
    // 默认下单方式只在管理员改过时参与（迁移 V53 写的初始行没有修改人）
    if (mode != null && mode.updatedBy() != null && mode.updatedAt() != null && (last.updatedAt() == null || mode.updatedAt().isAfter(last.updatedAt()))) {
      last = mode;
    }
    String by = last.updatedBy() == null ? null : names.of(List.of(last.updatedBy())).get(last.updatedBy());
    String m = MarketApi.AMOUNT.equals(mode == null ? null : mode.value().strip()) ? "amount" : "lots";
    return new Params(level.value().isEmpty() ? "100" : level.value(), null, Integer.parseInt(throttle.value().isEmpty() ? "5" : throttle.value()),
        Ops.time(last.updatedAt()), by, m);
  }

  /** 改交易参数（高危）：追保线（%）、追保通知间隔（分钟） */
  @Transactional
  Params updateParams(AdminContext actor, ParamsBody body) {
    ParamsBody b = body == null ? new ParamsBody(null, null, null, null) : body;
    String r = Audit.requireReason(b.reason());
    ValidationException.Collector c = new ValidationException.Collector();
    String level = b.marginCallLevel() == null ? null : ConfigKey.TRADING_MARGIN_CALL_LEVEL.normalize(b.marginCallLevel()).orElse(null);
    if (b.marginCallLevel() != null && (level == null || new BigDecimal(level).compareTo(new BigDecimal("1000")) > 0)) c.add("marginCallLevel", "invalid");
    String throttle = b.marginCallThrottleMinutes() == null ? null
        : ConfigKey.NOTIFY_MARGIN_CALL_THROTTLE_MINUTES.normalize(String.valueOf(b.marginCallThrottleMinutes())).orElse(null);
    if (b.marginCallThrottleMinutes() != null && throttle == null) c.add("marginCallThrottleMinutes", "invalid");
    String mode = b.defaultOrderMode() == null ? null : orderMode(b.defaultOrderMode());
    if (b.defaultOrderMode() != null && mode == null) c.add("defaultOrderMode", "invalid");
    c.throwIfAny();
    Params before = params();
    audit.run("params.update", "trading", true, r, () -> {
      LocalDateTime now = LocalDateTime.now(clock);
      if (level != null) config.set(ConfigKey.TRADING_MARGIN_CALL_LEVEL, level, actor.adminId(), now);
      if (throttle != null) config.set(ConfigKey.NOTIFY_MARGIN_CALL_THROTTLE_MINUTES, throttle, actor.adminId(), now);
      if (mode != null) config.set(ConfigKey.TRADING_DEFAULT_ORDER_MODE, mode, actor.adminId(), now);
      return Audit.Change.of(null,
          Map.of("marginCallLevel", before.marginCallLevel(), "marginCallThrottleMinutes", before.marginCallThrottleMinutes(), "defaultOrderMode",
              before.defaultOrderMode()),
          Map.of("marginCallLevel", level == null ? before.marginCallLevel() : level, "marginCallThrottleMinutes",
              throttle == null ? before.marginCallThrottleMinutes() : Integer.parseInt(throttle), "defaultOrderMode",
              mode == null ? before.defaultOrderMode() : mode.toLowerCase()));
    });
    return params();
  }

  /** lots / amount（大小写不限）→ 存的值 LOTS / AMOUNT；别的返回空 */
  static String orderMode(String v) {
    String s = v == null ? "" : v.strip().toUpperCase();
    return MarketApi.LOTS.equals(s) || MarketApi.AMOUNT.equals(s) ? s : null;
  }
}
