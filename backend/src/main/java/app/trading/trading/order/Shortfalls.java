package app.trading.trading.order;

import app.trading.common.config.ConfigKey;
import app.trading.common.config.SystemConfig;
import app.trading.risk.api.RiskApi;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 穿仓金额（12/01 按金额，技术方案第 5 节，迁移 V54）：平仓亏损超过保证金、被封顶的部分由平台承担，记在持仓的 shortfall 上。客户看不到。
 * <ul>
 *   <li>告警：当日（UTC）穿仓合计达到 {@code risk.shortfallAlertUsd}（0 = 不发）时给风控邮箱发一封邮件（模板 RISK_SHORTFALL）。
 *       一天只发一封（记在内存里，应用重启后当天再达到时会再发一封）。</li>
 *   <li>自动暂停（开关 {@code risk.amountAutoPause}，<b>默认关</b>）：打开后，某品种当日穿仓合计达到 {@code risk.amountPauseShortfallUsd}（0 = 不暂停）时
 *       拒绝这个品种的按金额开仓，客户看到的是现有的"品种暂停开仓"（不暴露风控信息）；按手数不受影响；第二天（UTC）自动恢复。</li>
 * </ul>
 */
@Component
class Shortfalls {

  private static final Logger log = LoggerFactory.getLogger(Shortfalls.class);
  static final String TEMPLATE = "RISK_SHORTFALL";

  private final OrderMapper mapper;
  private final RiskApi risk;
  private final SystemConfig config;
  private final Clock clock;
  /** 已经发过告警的那一天 */
  private final AtomicReference<LocalDate> alertedDay = new AtomicReference<>();

  Shortfalls(OrderMapper mapper, RiskApi risk, SystemConfig config, Clock clock) {
    this.mapper = mapper;
    this.risk = risk;
    this.config = config;
    this.clock = clock;
  }

  /** 穿仓金额：盈亏（未封顶）比 −保证金 还低的部分，正数；没有穿仓返回空 */
  static BigDecimal of(BigDecimal rawPnl, BigDecimal margin) {
    BigDecimal gap = margin.negate().subtract(rawPnl).setScale(OrderCalc.MONEY_SCALE, RoundingMode.HALF_UP);
    return gap.signum() > 0 ? gap : null;
  }

  LocalDateTime todayStart() {
    return LocalDate.now(clock).atStartOfDay();
  }

  /** 平仓的事务里、持仓已经写好 shortfall 之后调用：当日合计达到告警线并且今天还没发过就发邮件 */
  void recorded(PositionRow p, BigDecimal amount) {
    log.warn("穿仓 position={} symbol={} user={} shortfall={}", p.publicNo, p.symbol, p.userId, amount.toPlainString());
    BigDecimal line = config.decimal(ConfigKey.RISK_SHORTFALL_ALERT_USD, BigDecimal.ZERO);
    if (line.signum() <= 0) return;
    LocalDate today = LocalDate.now(clock);
    if (today.equals(alertedDay.get())) return;
    BigDecimal total = mapper.shortfallSince(today.atStartOfDay(), null);
    if (total.compareTo(line) < 0) return;
    LocalDate prev = alertedDay.getAndSet(today);
    if (today.equals(prev)) return;
    risk.notifyStaff(TEMPLATE, Map.of("total", money(total), "threshold", money(line), "symbol", p.symbol, "positionNo", String.valueOf(p.publicNo),
        "amount", money(amount)));
  }

  /** 自动暂停打开、这个品种当日穿仓合计达到阈值时为 true（只用于按金额开仓） */
  boolean amountPaused(String symbol) {
    if (!"true".equals(config.text(ConfigKey.RISK_AMOUNT_AUTO_PAUSE, "false").strip())) return false;
    BigDecimal line = config.decimal(ConfigKey.RISK_AMOUNT_PAUSE_SHORTFALL_USD, BigDecimal.ZERO);
    if (line.signum() <= 0) return false;
    return mapper.shortfallSince(todayStart(), symbol).compareTo(line) >= 0;
  }

  static String money(BigDecimal v) {
    return v.setScale(2, RoundingMode.HALF_UP).toPlainString();
  }
}
