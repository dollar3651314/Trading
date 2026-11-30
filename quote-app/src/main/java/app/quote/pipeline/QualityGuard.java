package app.quote.pipeline;

import app.quote.QuoteProperties;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 报价质量守卫，规则照搬现有系统（功能地图 M-05、M-06），按顺序判断，命中即返回：
 * 价格非正、买卖倒挂、点差率过大 → ABNORMAL；报价时间偏差过大 → STALE；
 * 单次跳变过大、短时波动过大 → ABNORMAL；价格长时间不变 → NO_QUOTE；否则 FRESH。
 * <ul>
 *   <li>12/01 审查 🟡1：点差、跳变、波动的阈值可以按品种类别配（{@link QuoteProperties#guard}，外汇最严、贵金属居中、加密货币和其他照旧）；</li>
 *   <li>12/01 审查 🟡1：<b>异常的报价不记成基准</b>（以前先记下再判断，一个持续的坏价第二条就被当成新基准、过了波动窗口就被接受）。
 *       只有正常的报价才更新上一条价格和波动窗口；最后一次正常报价超过 {@link QuoteProperties#rebaseAfter}（休市、断线、真的跳空）
 *       才用新价重新起算，并写日志。</li>
 * </ul>
 * 同一品种的报价由同一个线程按顺序调用（见 {@link QuoteProcessor}）。
 */
class QualityGuard {

  private static final Logger log = LoggerFactory.getLogger(QualityGuard.class);
  private static final MathContext MC = MathContext.DECIMAL64;

  private record Point(Instant at, BigDecimal mid) {}

  private static final class State {
    BigDecimal bid;
    BigDecimal ask;
    BigDecimal mid;
    Instant changedAt;
    /** 最后一次正常（FRESH 或 NO_QUOTE）的报价时间 */
    Instant acceptedAt;
    final Deque<Point> window = new ArrayDeque<>();
  }

  private final QuoteProperties p;
  private final Function<String, String> categoryOf;
  private final Map<String, State> states = new ConcurrentHashMap<>();

  QualityGuard(QuoteProperties p) {
    this(p, s -> null);
  }

  /** categoryOf：品种 → 类别（fx、metal…），用来取这一类的阈值 */
  QualityGuard(QuoteProperties p, Function<String, String> categoryOf) {
    this.p = p;
    this.categoryOf = categoryOf;
  }

  static BigDecimal mid(BigDecimal bid, BigDecimal ask) {
    return bid.add(ask).divide(BigDecimal.TWO, 8, java.math.RoundingMode.DOWN);
  }

  QuoteStatus evaluate(RawQuote q, Instant now) {
    QuoteProperties.Guard t = p.guard(categoryOf.apply(q.symbol()));
    if (q.bid().signum() <= 0 || q.ask().signum() <= 0) return QuoteStatus.ABNORMAL;
    if (q.bid().compareTo(q.ask()) >= 0) return QuoteStatus.ABNORMAL;
    BigDecimal mid = mid(q.bid(), q.ask());
    if (q.ask().subtract(q.bid()).divide(mid, MC).compareTo(t.maxSpreadRate()) > 0) return QuoteStatus.ABNORMAL;
    if (Math.abs(now.toEpochMilli() - q.time().toEpochMilli()) > p.staleAfter().toMillis()) return QuoteStatus.STALE;

    State s = states.computeIfAbsent(q.symbol(), k -> new State());
    if (s.acceptedAt != null && Duration.between(s.acceptedAt, now).compareTo(p.rebaseAfter()) > 0) {
      if (s.mid != null && mid.compareTo(s.mid) != 0) {
        log.warn("品种 {} 超过 {} 秒没有正常报价，用新价 {} 重新起算基准（原来 {}）", q.symbol(), p.rebaseAfter().toSeconds(), mid, s.mid);
      }
      s.mid = null;
      s.window.clear();
    }
    Instant from = now.minus(p.volatilityWindow());
    while (!s.window.isEmpty() && s.window.peekFirst().at().isBefore(from)) s.window.removeFirst();
    // 先判断，正常了才记下（异常的不改基准）
    if (s.mid != null && mid.subtract(s.mid).abs().divide(s.mid, MC).compareTo(t.maxTickJumpRate()) > 0) return QuoteStatus.ABNORMAL;
    if (!s.window.isEmpty()) {
      BigDecimal min = mid;
      BigDecimal max = mid;
      for (Point pt : s.window) {
        if (pt.mid().compareTo(min) < 0) min = pt.mid();
        if (pt.mid().compareTo(max) > 0) max = pt.mid();
      }
      if (max.subtract(min).divide(min, MC).compareTo(t.maxVolatilityRate()) > 0) return QuoteStatus.ABNORMAL;
    }

    boolean changed = s.bid == null || s.bid.compareTo(q.bid()) != 0 || s.ask.compareTo(q.ask()) != 0;
    if (changed) {
      s.bid = q.bid();
      s.ask = q.ask();
      s.changedAt = now;
    }
    s.mid = mid;
    s.acceptedAt = now;
    s.window.addLast(new Point(now, mid));
    if (!changed && s.changedAt.plus(p.unchangedMaxAge()).isBefore(now)) return QuoteStatus.NO_QUOTE;
    return QuoteStatus.FRESH;
  }
}
