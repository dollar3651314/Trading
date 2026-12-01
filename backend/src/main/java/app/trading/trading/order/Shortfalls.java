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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 穿仓金额（12/01 按金额，技术方案第 5 节，迁移 V54）：平仓亏损超过保证金、被封顶的部分由平台承担，记在持仓的 shortfall 上。客户看不到。
 * <ul>
 *   <li>告警：当日（UTC）穿仓合计（全部持仓）达到 {@code risk.shortfallAlertUsd}（0 = 不发）时给风控邮箱发一封邮件（模板 RISK_SHORTFALL）。
 *       <b>在平仓事务提交以后</b>检查和发送（PR #88 审查）：发邮件出错只记日志，绝不影响平仓；一天一封，发过的日期记在 {@code risk.shortfallAlertedDay}
 *       （库里，应用重启后不重发）；每次穿仓提交后都按库里的合计重新判断，所以两笔同时穿仓也不会漏。</li>
 *   <li>自动暂停（开关 {@code risk.amountAutoPause}，<b>默认关</b>）：打开后，某品种当日<b>按金额仓位</b>的穿仓合计达到 {@code risk.amountPauseShortfallUsd}
 *       （0 = 不暂停）时拒绝这个品种的按金额开仓，客户看到的是现有的"品种暂停开仓"（不暴露风控信息）；按手数不受影响；第二天（UTC）自动恢复。</li>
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

  /** 平仓的事务里、持仓已经写好 shortfall 之后调用：事务提交以后再判断要不要发告警（没有事务时马上判断）；出错只记日志 */
  void recorded(PositionRow p, BigDecimal amount) {
    log.warn("穿仓 position={} symbol={} user={} shortfall={}", p.publicNo, p.symbol, p.userId, amount.toPlainString());
    String symbol = p.symbol;
    String no = String.valueOf(p.publicNo);
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
        @Override
        public void afterCommit() {
          alertSafely(symbol, no, amount);
        }
      });
    } else {
      alertSafely(symbol, no, amount);
    }
  }

  void alertSafely(String symbol, String positionNo, BigDecimal amount) {
    try {
      alert(symbol, positionNo, amount);
    } catch (RuntimeException e) {
      log.error("穿仓告警没有发出（不影响平仓） position={}", positionNo, e);
    }
  }

  /** 当日合计达到告警线、今天还没发过：先发（写成邮件任务）再记日期，发失败下一笔穿仓会再试 */
  synchronized void alert(String symbol, String positionNo, BigDecimal amount) {
    BigDecimal line = config.decimal(ConfigKey.RISK_SHORTFALL_ALERT_USD, BigDecimal.ZERO);
    if (line.signum() <= 0) return;
    LocalDate today = LocalDate.now(clock);
    if (today.toString().equals(config.text(ConfigKey.RISK_SHORTFALL_ALERTED_DAY, "").strip())) return;
    BigDecimal total = mapper.shortfallSince(today.atStartOfDay(), null, false);
    if (total.compareTo(line) < 0) return;
    risk.notifyStaff(TEMPLATE, Map.of("total", money(total), "threshold", money(line), "symbol", symbol, "positionNo", positionNo, "amount", money(amount)));
    config.setBySystem(ConfigKey.RISK_SHORTFALL_ALERTED_DAY, today.toString(), LocalDateTime.now(clock));
  }

  /** 自动暂停打开、这个品种当日穿仓合计达到阈值时为 true（只用于按金额开仓） */
  boolean amountPaused(String symbol) {
    if (!"true".equals(config.text(ConfigKey.RISK_AMOUNT_AUTO_PAUSE, "false").strip())) return false;
    BigDecimal line = config.decimal(ConfigKey.RISK_AMOUNT_PAUSE_SHORTFALL_USD, BigDecimal.ZERO);
    if (line.signum() <= 0) return false;
    return mapper.shortfallSince(todayStart(), symbol, true).compareTo(line) >= 0;
  }

  static String money(BigDecimal v) {
    return v.setScale(2, RoundingMode.HALF_UP).toPlainString();
  }
}
