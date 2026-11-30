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
 *   <li>11/30 审查 🟡1：点差、跳变、波动的阈值可以按品种类别配（{@link QuoteProperties#guard}，外汇最严、贵金属居中、加密货币和其他照旧）；</li>
 *   <li>11/30 审查 🟡1：<b>异常的报价不记成基准</b>（以前先记下再判断，一个持续的坏价第二条就被当成新基准、过了波动窗口就被接受）。
 *       只有正常的报价才更新上一条价格和波动窗口。</li>
 *   <li>11/30 复审：什么时候重新起算基准（{@link QuoteProperties#rebaseAfter}，默认 5 分钟）分两种：
 *       (a) 这段时间<b>根本没有报价进来</b>，并且中间<b>跨过了休市</b>（收盘或开盘）→ 新价自动当基准；新价超出阈值时记一条"重新起算"（告警邮件）。
 *       11/30 修正：开市时段里断了一阵（没跨休市）、回来的新价超出阈值，不算 (a)，按 (b) 处理；</li>
 *   <li>
 *       (b) 报价一直在来、但<b>全被判成异常</b> → <b>不自动重新起算</b>，这个品种保持异常（不能交易）并告警（{@link #held}），
 *       只有备源或参考价在正常阈值内认同新价位（{@link #setConfirmer}），或者管理员确认（{@link #confirmRebase}，服务器命令
 *       {@code sudo trading quote-rebase}，有审计）才重新起算；每次重新起算都记下来（{@link #rebases}，告警邮件）。
 *       11/30 修正：管理员确认的是告警里显示的那个价格（{@link #held}）——确认后下一条报价要在阈值内接近它才当新基准，
 *       否则继续等确认、再告警（{@link #confirmMismatches}）。</li>
 * </ul>
 * 同一品种的报价由同一个线程按顺序调用（见 {@link QuoteProcessor}）。
 */
public class QualityGuard {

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
    /** 最后一次收到报价（不管正常不正常）的时间 */
    Instant seenAt;
    /** 情况 (b)：报价一直在来但全被判成异常，超过 rebase-after 了，等确认 */
    volatile boolean held;
    /** 被判异常的价格（held 时告警里显示） */
    volatile BigDecimal rejectedMid;
    /** 管理员确认过的价格（告警里显示的 rejectedMid）和确认人；下一条报价要在阈值内接近它才当新基准 */
    volatile BigDecimal confirmedMid;
    volatile String confirmedBy;
    /** 11/30 复审：读启动基准失败了，下一条报价再读；读到之前不接受任何报价（保持等确认） */
    boolean seedPending;
    /** 上一次读启动基准的时间（读失败后最多每 {@link #SEED_RETRY} 重读一次，数据库连不上时不让每条报价都去等连接） */
    Instant seedTriedAt;
    final Deque<Point> window = new ArrayDeque<>();
  }

  private final QuoteProperties p;
  private final Function<String, String> categoryOf;
  /** 品种在某个时刻是否开市（判断断档中间有没有跨过休市）；没给时当作一直开市（断档一律按 (b)） */
  private final java.util.function.BiPredicate<String, Instant> isOpen;
  /** 启动后每个品种第一次用到时的基准（最后一根已保存的 1 分钟 K 线的收盘价），没有为空 */
  private final Function<String, java.util.Optional<Seed>> seeder;

  /** 启动时的基准：mid = 价格，at = 这个价格的时间（当作"最后一次正常报价"和"最后一次收到报价"的时间） */
  public record Seed(BigDecimal mid, Instant at) {}

  /** 管理员确认后，下一条报价对不上确认价的记录（告警邮件） */
  private final Deque<Rebase> mismatches = new java.util.concurrent.ConcurrentLinkedDeque<>();
  private final Map<String, State> states = new ConcurrentHashMap<>();
  /** 重新起算基准的记录（最近的在后面，最多留 100 条） */
  private final Deque<Rebase> rebases = new java.util.concurrent.ConcurrentLinkedDeque<>();
  /** 备源 / 参考价是否在正常阈值内认同这个价位（{@code feed.QuoteRouter} 设置；没有设置时不认同） */
  private volatile java.util.function.BiPredicate<String, BigDecimal> confirmer = (sym, mid) -> false;

  /** 一次重新起算：how = gap（休市、断线后的跳空）/ confirmed（备源或参考价认同）/ admin（管理员确认） */
  public record Rebase(String symbol, Instant at, String how, BigDecimal from, BigDecimal to, String by) {}

  QualityGuard(QuoteProperties p) {
    this(p, s -> null);
  }

  /** categoryOf：品种 → 类别（fx、metal…），用来取这一类的阈值 */
  QualityGuard(QuoteProperties p, Function<String, String> categoryOf) {
    this(p, categoryOf, (s, t) -> true);
  }

  /** isOpen：品种在某个时刻是否开市（{@code SymbolCatalog.isOpen}） */
  QualityGuard(QuoteProperties p, Function<String, String> categoryOf, java.util.function.BiPredicate<String, Instant> isOpen) {
    this(p, categoryOf, isOpen, sym -> java.util.Optional.empty());
  }

  /**
   * seeder：11/30 审查——重启后没有基准，第一条报价以前不经检查就被接受。现在每个品种第一次用到时，用最后一根已保存的 K 线收盘价当基准
   * （时间当作"最后一次正常报价"）：第一条报价超出阈值时照常判异常；基准已经超过 rebase-after，只有中间跨过了休市才自动接受，
   * 否则按情况 (b) 等备源 / 参考价认同或管理员确认
   */
  QualityGuard(QuoteProperties p, Function<String, String> categoryOf, java.util.function.BiPredicate<String, Instant> isOpen,
      Function<String, java.util.Optional<Seed>> seeder) {
    this.p = p;
    this.categoryOf = categoryOf;
    this.isOpen = isOpen;
    this.seeder = seeder;
  }

  /** 读启动基准失败后多久重读一次 */
  static final Duration SEED_RETRY = Duration.ofSeconds(5);

  private State newState(String symbol) {
    State s = new State();
    s.seedPending = !loadSeed(s, symbol);
    return s;
  }

  /** 读启动基准并填进去；返回是否读成功（没有保存过的价格也算成功） */
  private boolean loadSeed(State s, String symbol) {
    try {
      seeder.apply(symbol).ifPresent(seed -> {
        s.mid = seed.mid();
        s.acceptedAt = seed.at();
        s.seenAt = seed.at();
        log.info("品种 {} 用最后保存的价格 {}（{}）当质量守卫的基准", symbol, seed.mid(), seed.at());
      });
      return true;
    } catch (RuntimeException e) {
      log.warn("品种 {} 读取启动基准失败，下一条报价再读；读到之前这个品种保持异常：{}", symbol, e.toString());
      return false;
    }
  }

  /** 断档最多按分钟看这么多次（约 13.9 天） */
  static final int CROSSED_CLOSE_SCAN_LIMIT = 20000;

  /**
   * from 到 to 之间这个品种有没有休市的时候，每分钟看一次（交易时段按分钟配置，分钟粒度够用）。
   * 最多看 {@link #CROSSED_CLOSE_SCAN_LIMIT} 次：防止很长的断档（例如品种停用了几个月）每条报价都扫几十万次。
   * 11/30 审查：超过上限时<b>按"没有跨过休市"处理</b>（fail closed）——新价超出阈值就按情况 (b) 等备源 / 参考价认同或管理员确认，
   * 不自动接受（以前是当作跨过了休市、自动接受）
   */
  private boolean crossedClose(String symbol, Instant from, Instant to) {
    int n = 0;
    for (Instant t = from; t.isBefore(to); t = t.plusSeconds(60)) {
      if (++n > CROSSED_CLOSE_SCAN_LIMIT) {
        log.warn("品种 {} 的断档太长（{} → {}），超过 {} 分钟不再逐分钟检查，按没有跨过休市处理（要确认）", symbol, from, to, CROSSED_CLOSE_SCAN_LIMIT);
        return false;
      }
      if (!isOpen.test(symbol, t)) return true;
    }
    return !isOpen.test(symbol, to.minusMillis(1));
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

    State s = states.computeIfAbsent(q.symbol(), this::newState);
    // 11/30 复审：启动基准没读到（例如数据库一时连不上）→ 每条报价重读；读到之前不接受报价（不能不经检查就当基准），
    // 进"等确认"并告警（quote.guard-hold）；管理员确认告警里的价格后，接近它的报价可以当新基准
    if (s.seedPending) {
      boolean retry = s.seedTriedAt == null || Duration.between(s.seedTriedAt, now).compareTo(SEED_RETRY) >= 0;
      if (retry) s.seedTriedAt = now;
      if (retry && loadSeed(s, q.symbol())) {
        s.seedPending = false;
      } else {
        BigDecimal want = s.confirmedMid;
        if (want != null && mid.subtract(want).abs().divide(want, MC).compareTo(t.maxTickJumpRate()) <= 0) {
          s.seedPending = false;
          s.confirmedMid = null;
          rebase(s, q.symbol(), now, mid, "admin", s.confirmedBy);
        } else {
          if (want != null) {
            log.error("品种 {} 管理员确认的价格是 {}，下一条报价 {} 对不上（启动基准也还没读到），继续等确认", q.symbol(), want, mid);
            mismatches.addLast(new Rebase(q.symbol(), now, "admin-mismatch", want, mid, s.confirmedBy));
            while (mismatches.size() > 100) mismatches.pollFirst();
          }
          s.confirmedMid = null;
          s.confirmedBy = null;
          if (!s.held) log.error("品种 {} 读不到启动基准，报价先不接受，等数据库恢复或管理员确认（sudo trading quote-rebase）", q.symbol());
          s.held = true;
          s.rejectedMid = mid;
          s.seenAt = now;
          return QuoteStatus.ABNORMAL;
        }
      }
    }
    Instant prevSeen = s.seenAt;
    s.seenAt = now;
    Instant from = now.minus(p.volatilityWindow());
    while (!s.window.isEmpty() && s.window.peekFirst().at().isBefore(from)) s.window.removeFirst();
    // 先判断，正常了才记下（异常的不改基准）
    if (anomalous(s, mid, t)) {
      // 管理员确认过（情况 (b)）：这条报价要在阈值内接近确认的价格才当新基准，否则继续等确认（报价回到原来的价位就按正常接受）
      boolean adminRebased = false;
      if (s.confirmedMid != null) {
        BigDecimal want = s.confirmedMid;
        String by = s.confirmedBy;
        s.confirmedMid = null;
        s.confirmedBy = null;
        if (mid.subtract(want).abs().divide(want, MC).compareTo(t.maxTickJumpRate()) <= 0) {
          rebase(s, q.symbol(), now, mid, "admin", by);
          adminRebased = true;
        } else {
          log.error("品种 {} 管理员确认的价格是 {}，下一条报价 {} 对不上，继续等确认", q.symbol(), want, mid);
          mismatches.addLast(new Rebase(q.symbol(), now, "admin-mismatch", want, mid, by));
          while (mismatches.size() > 100) mismatches.pollFirst();
          s.held = true;
          s.rejectedMid = mid;
          return QuoteStatus.ABNORMAL;
        }
      }
      boolean expired = s.acceptedAt != null && Duration.between(s.acceptedAt, now).compareTo(p.rebaseAfter()) > 0;
      boolean gap = prevSeen == null || Duration.between(prevSeen, now).compareTo(p.rebaseAfter()) > 0;
      if (adminRebased) {
        // 管理员确认的价位，接着当新基准
      } else if (expired && gap && prevSeen != null && crossedClose(q.symbol(), prevSeen, now)) {
        rebase(s, q.symbol(), now, mid, "gap", null); // (a) 这段时间根本没有报价进来，并且跨过了休市：休市后的跳空
      } else if (expired && confirmer.test(q.symbol(), mid)) {
        rebase(s, q.symbol(), now, mid, "confirmed", null); // (b) 但备源 / 参考价认同新价位
      } else {
        if (expired && !s.held) {
          s.held = true;
          log.error("品种 {} 超过 {} 秒报价一直被判成异常（最新 {}，基准 {}），保持暂停，等备源 / 参考价认同或管理员确认（sudo trading quote-rebase）",
              q.symbol(), p.rebaseAfter().toSeconds(), mid, s.mid);
        }
        s.rejectedMid = mid;
        return QuoteStatus.ABNORMAL;
      }
    }

    boolean changed = s.bid == null || s.bid.compareTo(q.bid()) != 0 || s.ask.compareTo(q.ask()) != 0;
    if (changed) {
      s.bid = q.bid();
      s.ask = q.ask();
      s.changedAt = now;
    }
    s.mid = mid;
    s.acceptedAt = now;
    s.held = false;
    s.rejectedMid = null;
    s.confirmedMid = null;
    s.confirmedBy = null;
    s.window.addLast(new Point(now, mid));
    if (!changed && s.changedAt.plus(p.unchangedMaxAge()).isBefore(now)) return QuoteStatus.NO_QUOTE;
    return QuoteStatus.FRESH;
  }

  /** 单次跳变或短时波动超过阈值 */
  private static boolean anomalous(State s, BigDecimal mid, QuoteProperties.Guard t) {
    if (s.mid != null && mid.subtract(s.mid).abs().divide(s.mid, MC).compareTo(t.maxTickJumpRate()) > 0) return true;
    if (s.window.isEmpty()) return false;
    BigDecimal min = mid;
    BigDecimal max = mid;
    for (Point pt : s.window) {
      if (pt.mid().compareTo(min) < 0) min = pt.mid();
      if (pt.mid().compareTo(max) > 0) max = pt.mid();
    }
    return max.subtract(min).divide(min, MC).compareTo(t.maxVolatilityRate()) > 0;
  }

  /** 清掉基准，这条（或下一条）报价当新基准，并记一条 */
  private void rebase(State s, String symbol, Instant now, BigDecimal to, String how, String by) {
    BigDecimal old = s.mid;
    log.warn("品种 {} 重新起算基准（{}）：{} → {}{}", symbol, how, old, to == null ? "下一条报价" : to, by == null ? "" : "，确认人 " + by);
    rebases.addLast(new Rebase(symbol, now, how, old, to, by));
    while (rebases.size() > 100) rebases.pollFirst();
    s.mid = null;
    s.window.clear();
    s.held = false;
  }

  void setConfirmer(java.util.function.BiPredicate<String, BigDecimal> c) {
    this.confirmer = c;
  }

  /** 正在等确认的品种 → 被判异常的最新价格（情况 (b)） */
  Map<String, BigDecimal> held() {
    Map<String, BigDecimal> out = new java.util.TreeMap<>();
    states.forEach((k, s) -> {
      if (s.held) out.put(k, s.rejectedMid);
    });
    return out;
  }

  /** at 以后的重新起算记录 */
  java.util.List<Rebase> rebases(Instant since) {
    return rebases.stream().filter(r -> !r.at().isBefore(since)).toList();
  }

  /**
   * 管理员确认（情况 (b)）：确认的是告警里显示的价格（rejectedMid）。下一条报价在阈值内接近它才当新基准（记一条重新起算），
   * 对不上就继续等确认、再告警。只对正在等确认的品种有效，返回是否接受了确认。要在这个品种的处理线程上调用
   */
  boolean confirmRebase(String symbol, Instant now, String by) {
    State s = states.get(symbol);
    if (s == null || !s.held || s.rejectedMid == null) return false;
    s.confirmedMid = s.rejectedMid;
    s.confirmedBy = by;
    log.warn("品种 {} 管理员 {} 确认新价位 {}，下一条报价在阈值内接近它就重新起算", symbol, by, s.rejectedMid);
    return true;
  }

  /** since 以后"管理员确认了、但下一条报价对不上"的记录（from = 确认的价格，to = 实际的报价） */
  java.util.List<Rebase> confirmMismatches(Instant since) {
    return mismatches.stream().filter(r -> !r.at().isBefore(since)).toList();
  }
}
