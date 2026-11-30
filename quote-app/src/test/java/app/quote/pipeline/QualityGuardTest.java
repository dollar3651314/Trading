package app.quote.pipeline;

import static org.assertj.core.api.Assertions.assertThat;

import app.quote.QuoteProperties;
import app.quote.pipeline.QuoteStatus;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 质量守卫的每条规则（沿用现有系统阈值：点差 5%、时间偏差 5 秒、不变 1 分钟、跳变 10%、60 秒波动 5%）。 */
class QualityGuardTest {

  static final QuoteProperties P = new QuoteProperties("none", Duration.ofMillis(500), Duration.ofSeconds(5), Duration.ofMinutes(1),
      new BigDecimal("0.05"), new BigDecimal("0.10"), new BigDecimal("0.05"), Duration.ofSeconds(60));
  static final Instant T0 = Instant.parse("2026-10-14T10:00:00Z");

  static RawQuote q(String bid, String ask, Instant at) {
    return new RawQuote("EURUSD", new BigDecimal(bid), new BigDecimal(ask), at);
  }

  @Test
  void 正常报价是FRESH() {
    assertThat(new QualityGuard(P).evaluate(q("1.1000", "1.1002", T0), T0)).isEqualTo(QuoteStatus.FRESH);
  }

  @Test
  void 价格非正_买卖倒挂_点差过大是ABNORMAL() {
    QualityGuard g = new QualityGuard(P);
    assertThat(g.evaluate(q("0", "1.1", T0), T0)).isEqualTo(QuoteStatus.ABNORMAL);
    assertThat(g.evaluate(q("1.1002", "1.1000", T0), T0)).isEqualTo(QuoteStatus.ABNORMAL);
    assertThat(g.evaluate(q("1.00", "1.06", T0), T0)).isEqualTo(QuoteStatus.ABNORMAL);
  }

  @Test
  void 报价时间偏差超过5秒是STALE() {
    assertThat(new QualityGuard(P).evaluate(q("1.1000", "1.1002", T0.minusSeconds(6)), T0)).isEqualTo(QuoteStatus.STALE);
  }

  @Test
  void 价格超过1分钟不变是NO_QUOTE() {
    QualityGuard g = new QualityGuard(P);
    g.evaluate(q("1.1000", "1.1002", T0), T0);
    Instant later = T0.plusSeconds(61);
    assertThat(g.evaluate(q("1.1000", "1.1002", later), later)).isEqualTo(QuoteStatus.NO_QUOTE);
    assertThat(g.evaluate(q("1.1001", "1.1003", later), later)).as("价格变了就恢复").isEqualTo(QuoteStatus.FRESH);
  }

  @Test
  void 单次跳变超过10百分比是ABNORMAL() {
    QualityGuard g = new QualityGuard(P);
    g.evaluate(q("1.0000", "1.0002", T0), T0);
    assertThat(g.evaluate(q("1.1100", "1.1102", T0.plusSeconds(1)), T0.plusSeconds(1))).isEqualTo(QuoteStatus.ABNORMAL);
  }

  @Test
  void 六十秒内波动超过5百分比是ABNORMAL() {
    QualityGuard g = new QualityGuard(P);
    String[] steps = {"1.0000", "1.0300", "1.0600"};
    QuoteStatus last = null;
    for (int i = 0; i < steps.length; i++) {
      Instant at = T0.plusSeconds(i * 10L);
      BigDecimal bid = new BigDecimal(steps[i]);
      last = g.evaluate(new RawQuote("EURUSD", bid, bid.add(new BigDecimal("0.0002")), at), at);
    }
    assertThat(last).isEqualTo(QuoteStatus.ABNORMAL);
  }

  // ---- 11/30 审查 🟡1：按类别的阈值；异常的报价不记成基准 ----

  static final QuoteProperties BY_CLASS = new QuoteProperties("none", Duration.ofMillis(500), Duration.ofSeconds(5), Duration.ofMinutes(1),
      new BigDecimal("0.05"), new BigDecimal("0.10"), new BigDecimal("0.05"), Duration.ofSeconds(60),
      Map.of("FX", new QuoteProperties.Guard(new BigDecimal("0.003"), new BigDecimal("0.008"), new BigDecimal("0.02")),
          "metal", new QuoteProperties.Guard(new BigDecimal("0.01"), new BigDecimal("0.03"), new BigDecimal("0.035"))),
      Duration.ofMinutes(5));

  static QualityGuard byClass() {
    return new QualityGuard(BY_CLASS, sym -> switch (sym) {
      case "EURUSD" -> "fx";
      case "XAUUSD" -> "metal";
      case "BTCUSD" -> "crypto";
      default -> null;
    });
  }

  static RawQuote q(String sym, String bid, String ask, Instant at) {
    return new RawQuote(sym, new BigDecimal(bid), new BigDecimal(ask), at);
  }

  @Test
  void 外汇单次跳变超过0点8百分比是ABNORMAL_加密货币还是10百分比() {
    QualityGuard g = byClass();
    g.evaluate(q("EURUSD", "1.10000", "1.10002", T0), T0);
    assertThat(g.evaluate(q("EURUSD", "1.10700", "1.10702", T0.plusSeconds(1)), T0.plusSeconds(1))).as("0.64%").isEqualTo(QuoteStatus.FRESH);
    assertThat(g.evaluate(q("EURUSD", "1.11700", "1.11702", T0.plusSeconds(2)), T0.plusSeconds(2))).as("又跳 0.9%").isEqualTo(QuoteStatus.ABNORMAL);
    g.evaluate(q("BTCUSD", "68000", "68001", T0), T0);
    assertThat(g.evaluate(q("BTCUSD", "71000", "71001", T0.plusSeconds(1)), T0.plusSeconds(1))).as("加密货币 4.4% 照旧正常（外汇早就异常）").isEqualTo(QuoteStatus.FRESH);
    g.evaluate(q("XAUUSD", "4170.0", "4170.4", T0), T0);
    assertThat(g.evaluate(q("XAUUSD", "4250.0", "4250.4", T0.plusSeconds(1)), T0.plusSeconds(1))).as("黄金 1.9%").isEqualTo(QuoteStatus.FRESH);
    assertThat(g.evaluate(q("XAUUSD", "4400.0", "4400.4", T0.plusSeconds(2)), T0.plusSeconds(2))).as("黄金又跳 3.5%").isEqualTo(QuoteStatus.ABNORMAL);
  }

  @Test
  void 外汇60秒波动超过2百分比是ABNORMAL_点差超过0点3百分比是ABNORMAL() {
    QualityGuard g = byClass();
    String[] steps = {"1.10000", "1.10700", "1.11400", "1.12100", "1.12500"};
    QuoteStatus last = null;
    for (int i = 0; i < steps.length; i++) {
      Instant at = T0.plusSeconds(i * 10L);
      last = g.evaluate(q("EURUSD", steps[i], new BigDecimal(steps[i]).add(new BigDecimal("0.00002")).toPlainString(), at), at);
    }
    assertThat(last).as("40 秒内 2.27%（每一步都不到 0.8%）").isEqualTo(QuoteStatus.ABNORMAL);
    assertThat(byClass().evaluate(q("EURUSD", "1.1000", "1.1040", T0), T0)).as("点差 0.36%").isEqualTo(QuoteStatus.ABNORMAL);
    assertThat(byClass().evaluate(q("BTCUSD", "68000", "68300", T0), T0)).as("加密货币点差 0.44% 照旧正常").isEqualTo(QuoteStatus.FRESH);
  }

  @Test
  void 异常的报价不记成基准_持续的坏价一直是ABNORMAL_回到正常价马上恢复() {
    QualityGuard g = byClass();
    g.evaluate(q("EURUSD", "1.10000", "1.10002", T0), T0);
    for (int i = 1; i <= 120; i++) {
      Instant at = T0.plusSeconds(i);
      assertThat(g.evaluate(q("EURUSD", "1.20000", "1.20002", at), at)).as("第 %d 秒的坏价", i).isEqualTo(QuoteStatus.ABNORMAL);
      if (i % 2 == 0) {
        String bid = i % 4 == 0 ? "1.10001" : "1.10002"; // 正常价每次稍微变一点（一直不变 1 分钟会是 NO_QUOTE）
        assertThat(g.evaluate(q("EURUSD", bid, "1.10004", at), at)).as("中间夹着正常价").isEqualTo(QuoteStatus.FRESH);
      }
    }
  }

  /** 和 byClass 一样，另外 T0 + 1 小时到 T0 + 48 小时休市（模拟周末） */
  static QualityGuard withWeekend() {
    Instant close = T0.plus(Duration.ofHours(1));
    Instant open = T0.plus(Duration.ofHours(48));
    return new QualityGuard(BY_CLASS, sym -> switch (sym) {
      case "EURUSD" -> "fx";
      case "XAUUSD" -> "metal";
      default -> null;
    }, (sym, t) -> t.isBefore(close) || !t.isBefore(open));
  }

  @Test
  void 情况a_没有报价进来并且跨过了休市_周末跳空自动重新起算并记一条_没超阈值的不记() {
    QualityGuard g = withWeekend();
    g.evaluate(q("EURUSD", "1.10000", "1.10002", T0), T0);
    Instant monday = T0.plus(Duration.ofHours(49));
    assertThat(g.evaluate(q("EURUSD", "1.12000", "1.12002", monday), monday)).as("跳空 1.8%，中间跨过了休市").isEqualTo(QuoteStatus.FRESH);
    assertThat(g.rebases(T0)).singleElement().satisfies(r -> {
      assertThat(r.symbol()).isEqualTo("EURUSD");
      assertThat(r.how()).isEqualTo("gap");
      assertThat(r.to()).isEqualByComparingTo("1.12001");
    });
    g.evaluate(q("XAUUSD", "4170.0", "4170.4", T0), T0);
    assertThat(g.evaluate(q("XAUUSD", "4175.0", "4175.4", monday), monday)).isEqualTo(QuoteStatus.FRESH);
    assertThat(g.rebases(T0)).as("没超阈值的不算重新起算").hasSize(1);
    assertThat(g.held()).isEmpty();
  }

  @Test
  void 开市时段里断了6分钟没跨休市_回来跳了3个百分点_按情况b保持异常等确认() {
    QualityGuard g = withWeekend();
    g.evaluate(q("EURUSD", "1.10000", "1.10002", T0), T0);
    Instant back = T0.plus(Duration.ofMinutes(6));
    assertThat(g.evaluate(q("EURUSD", "1.13300", "1.13302", back), back)).isEqualTo(QuoteStatus.ABNORMAL);
    assertThat(g.held()).containsOnlyKeys("EURUSD");
    assertThat(g.held().get("EURUSD")).isEqualByComparingTo("1.13301");
    assertThat(g.rebases(T0)).isEmpty();
    Instant later = back.plusSeconds(1);
    assertThat(g.evaluate(q("EURUSD", "1.13300", "1.13302", later), later)).as("一直这个价也不自动接受").isEqualTo(QuoteStatus.ABNORMAL);
  }

  @Test
  void 情况b_报价一直在来但全被判异常_超过5分钟也不自动重新起算_保持异常_等确认() {
    QualityGuard g = byClass();
    g.evaluate(q("EURUSD", "1.10000", "1.10002", T0), T0);
    for (int i = 1; i <= 900; i++) {
      Instant t = T0.plusSeconds(i);
      assertThat(g.evaluate(q("EURUSD", "1.20000", "1.20002", t), t)).as("第 %d 秒", i).isEqualTo(QuoteStatus.ABNORMAL);
    }
    assertThat(g.held()).containsOnlyKeys("EURUSD");
    assertThat(g.held().get("EURUSD")).isEqualByComparingTo("1.20001");
    assertThat(g.rebases(T0)).isEmpty();
    // 正常价回来：马上恢复，不再等确认
    Instant back = T0.plusSeconds(901);
    assertThat(g.evaluate(q("EURUSD", "1.10001", "1.10003", back), back)).isEqualTo(QuoteStatus.FRESH);
    assertThat(g.held()).isEmpty();
  }

  @Test
  void 情况b_备源或参考价在阈值内认同新价位_自动重新起算并记一条() {
    QualityGuard g = byClass();
    java.util.concurrent.atomic.AtomicBoolean agrees = new java.util.concurrent.atomic.AtomicBoolean(false);
    g.setConfirmer((sym, mid) -> agrees.get() && sym.equals("EURUSD") && mid.compareTo(new BigDecimal("1.12001")) == 0);
    g.evaluate(q("EURUSD", "1.10000", "1.10002", T0), T0);
    Instant t = T0;
    for (int i = 1; i <= 120; i++) {
      t = T0.plusSeconds(i);
      assertThat(g.evaluate(q("EURUSD", "1.12000", "1.12002", t), t)).as("没过 5 分钟，备源认同也不改").isEqualTo(QuoteStatus.ABNORMAL);
      if (i == 60) agrees.set(true);
    }
    for (int i = 121; i <= 301; i++) {
      t = T0.plusSeconds(i);
      g.evaluate(q("EURUSD", "1.12000", "1.12002", t), t);
    }
    assertThat(g.rebases(T0)).singleElement().satisfies(r -> assertThat(r.how()).isEqualTo("confirmed"));
    Instant next = t.plusSeconds(1);
    assertThat(g.evaluate(q("EURUSD", "1.12001", "1.12003", next), next)).isEqualTo(QuoteStatus.FRESH);
    assertThat(g.held()).isEmpty();
  }

  @Test
  void 情况b_管理员确认告警里的价格_下一条报价接近它才当新基准_没在等确认的品种确认无效() {
    QualityGuard g = byClass();
    g.evaluate(q("EURUSD", "1.10000", "1.10002", T0), T0);
    g.evaluate(q("XAUUSD", "4170.0", "4170.4", T0), T0);
    Instant t = T0;
    for (int i = 1; i <= 301; i++) {
      t = T0.plusSeconds(i);
      g.evaluate(q("EURUSD", "1.20000", "1.20002", t), t);
    }
    assertThat(g.held().get("EURUSD")).as("告警里显示的价格").isEqualByComparingTo("1.20001");
    assertThat(g.confirmRebase("XAUUSD", t, "server:ops")).as("XAUUSD 没在等确认").isFalse();
    assertThat(g.confirmRebase("EURUSD", t, "server:ops")).isTrue();
    assertThat(g.rebases(T0)).as("确认了，但要等下一条报价").isEmpty();
    Instant next = t.plusSeconds(1);
    assertThat(g.evaluate(q("EURUSD", "1.20100", "1.20102", next), next)).as("和确认的价格差 0.08%").isEqualTo(QuoteStatus.FRESH);
    assertThat(g.held()).isEmpty();
    assertThat(g.rebases(T0)).singleElement().satisfies(r -> {
      assertThat(r.how()).isEqualTo("admin");
      assertThat(r.by()).isEqualTo("server:ops");
      assertThat(r.from()).isEqualByComparingTo("1.10001");
      assertThat(r.to()).isEqualByComparingTo("1.20101");
    });
    assertThat(g.confirmRebase("EURUSD", next, "server:ops")).as("已经正常了，不能再确认").isFalse();
  }

  @Test
  void 情况b_管理员确认后下一条报价对不上确认的价格_继续等确认并记一条_再确认对得上才生效() {
    QualityGuard g = byClass();
    g.evaluate(q("EURUSD", "1.10000", "1.10002", T0), T0);
    Instant t = T0;
    for (int i = 1; i <= 301; i++) {
      t = T0.plusSeconds(i);
      g.evaluate(q("EURUSD", "1.20000", "1.20002", t), t);
    }
    assertThat(g.confirmRebase("EURUSD", t, "server:ops")).isTrue();
    Instant next = t.plusSeconds(1);
    assertThat(g.evaluate(q("EURUSD", "1.30000", "1.30002", next), next)).as("下一条跑到 1.30，和确认的 1.20 对不上").isEqualTo(QuoteStatus.ABNORMAL);
    assertThat(g.held().get("EURUSD")).as("继续等确认，告警里显示新的价格").isEqualByComparingTo("1.30001");
    assertThat(g.rebases(T0)).isEmpty();
    assertThat(g.confirmMismatches(T0)).singleElement().satisfies(r -> {
      assertThat(r.from()).isEqualByComparingTo("1.20001");
      assertThat(r.to()).isEqualByComparingTo("1.30001");
    });
    assertThat(g.confirmRebase("EURUSD", next, "server:ops")).isTrue();
    Instant again = next.plusSeconds(1);
    assertThat(g.evaluate(q("EURUSD", "1.30000", "1.30002", again), again)).isEqualTo(QuoteStatus.FRESH);
    assertThat(g.rebases(T0)).singleElement().satisfies(r -> assertThat(r.to()).isEqualByComparingTo("1.30001"));
  }

  @Test
  void 情况b_确认以后报价回到原来的价位_按正常接受_确认作废() {
    QualityGuard g = byClass();
    g.evaluate(q("EURUSD", "1.10000", "1.10002", T0), T0);
    Instant t = T0;
    for (int i = 1; i <= 301; i++) {
      t = T0.plusSeconds(i);
      g.evaluate(q("EURUSD", "1.20000", "1.20002", t), t);
    }
    g.confirmRebase("EURUSD", t, "server:ops");
    Instant next = t.plusSeconds(1);
    assertThat(g.evaluate(q("EURUSD", "1.10002", "1.10004", next), next)).isEqualTo(QuoteStatus.FRESH);
    assertThat(g.held()).isEmpty();
    Instant later = next.plusSeconds(1);
    assertThat(g.evaluate(q("EURUSD", "1.20000", "1.20002", later), later)).as("确认已经作废，1.20 又是异常").isEqualTo(QuoteStatus.ABNORMAL);
  }

  // ---- 11/30 审查：重启后用最后保存的价格当基准；断档扫描上限按"没跨过休市"处理 ----

  /** 带启动基准：EURUSD 的最后保存价 1.10001（时间 seedAt）；isOpen 同 withWeekend */
  static QualityGuard seeded(Instant seedAt, java.util.function.BiPredicate<String, Instant> isOpen) {
    return new QualityGuard(BY_CLASS, sym -> "EURUSD".equals(sym) ? "fx" : null, isOpen,
        sym -> "EURUSD".equals(sym) ? java.util.Optional.of(new QualityGuard.Seed(new BigDecimal("1.10001"), seedAt)) : java.util.Optional.empty());
  }

  static final java.util.function.BiPredicate<String, Instant> ALWAYS_OPEN = (sym, t) -> true;

  @Test
  void 重启后第一条报价和最后保存的价格比_超出阈值是异常_不再不经检查就接受() {
    QualityGuard g = seeded(T0.minusSeconds(60), ALWAYS_OPEN);
    assertThat(g.evaluate(q("EURUSD", "1.13300", "1.13302", T0), T0)).as("重启 1 分钟，跳了 3%").isEqualTo(QuoteStatus.ABNORMAL);
    assertThat(g.evaluate(q("EURUSD", "1.10100", "1.10102", T0.plusSeconds(1)), T0.plusSeconds(1))).as("接近保存的价格").isEqualTo(QuoteStatus.FRESH);
    assertThat(g.rebases(T0.minusSeconds(3600))).isEmpty();
  }

  @Test
  void 重启时保存的价格已经超过5分钟_中间没跨休市_第一条超出阈值的报价按情况b等确认_备源认同才接受() {
    QualityGuard g = seeded(T0.minus(Duration.ofMinutes(10)), ALWAYS_OPEN);
    assertThat(g.evaluate(q("EURUSD", "1.13300", "1.13302", T0), T0)).isEqualTo(QuoteStatus.ABNORMAL);
    assertThat(g.held()).as("马上进入等确认").containsOnlyKeys("EURUSD");
    java.util.concurrent.atomic.AtomicBoolean agrees = new java.util.concurrent.atomic.AtomicBoolean(true);
    g.setConfirmer((sym, mid) -> agrees.get());
    Instant t = T0.plusSeconds(1);
    assertThat(g.evaluate(q("EURUSD", "1.13300", "1.13302", t), t)).as("备源认同").isEqualTo(QuoteStatus.FRESH);
    assertThat(g.rebases(T0)).singleElement().satisfies(r -> assertThat(r.how()).isEqualTo("confirmed"));
  }

  @Test
  void 重启时保存的价格是休市前的_跨过休市_第一条跳空的报价自动接受并记一条() {
    Instant close = T0.minus(Duration.ofHours(47));
    Instant open = T0.minus(Duration.ofMinutes(1));
    QualityGuard g = seeded(T0.minus(Duration.ofHours(48)), (sym, t) -> t.isBefore(close) || !t.isBefore(open));
    assertThat(g.evaluate(q("EURUSD", "1.12000", "1.12002", T0), T0)).isEqualTo(QuoteStatus.FRESH);
    assertThat(g.rebases(T0.minus(Duration.ofDays(3)))).singleElement().satisfies(r -> {
      assertThat(r.how()).isEqualTo("gap");
      assertThat(r.from()).isEqualByComparingTo("1.10001");
    });
  }

  @Test
  void 没有保存的价格_第一条报价照旧当基准() {
    QualityGuard g = seeded(T0, ALWAYS_OPEN);
    assertThat(g.evaluate(q("XAUUSD", "4170.0", "4170.4", T0), T0)).isEqualTo(QuoteStatus.FRESH);
  }

  @Test
  void 断档超过2万分钟不再逐分钟检查_按没有跨过休市处理_要确认() {
    // 休市在第 15～16 天之间（超过 2 万分钟 ≈ 13.9 天才出现），断档 20 天
    Instant close = T0.minus(Duration.ofDays(5));
    Instant open = T0.minus(Duration.ofDays(4));
    QualityGuard g = seeded(T0.minus(Duration.ofDays(20)), (sym, t) -> t.isBefore(close) || !t.isBefore(open));
    assertThat(g.evaluate(q("EURUSD", "1.13300", "1.13302", T0), T0)).as("扫到上限还没看到休市：不自动接受").isEqualTo(QuoteStatus.ABNORMAL);
    assertThat(g.held()).containsOnlyKeys("EURUSD");
    assertThat(QualityGuard.CROSSED_CLOSE_SCAN_LIMIT).isEqualTo(20000);
  }

  @Test
  void 启动基准取最后一根保存的1分钟K线的收盘价_时间是这根K线结束的时刻() {
    app.quote.kline.KlineService klines = org.mockito.Mockito.mock(app.quote.kline.KlineService.class);
    long start = T0.getEpochSecond() - 120;
    org.mockito.Mockito.when(klines.history("EURUSD", app.quote.protocol.Timeframe.M1, 1)).thenReturn(java.util.List.of(
        new app.quote.kline.Bar("EURUSD", app.quote.protocol.Timeframe.M1, start, new BigDecimal("1.1"), new BigDecimal("1.2"), new BigDecimal("1.0"),
            new BigDecimal("1.15"), 3)));
    org.mockito.Mockito.when(klines.history("GBPUSD", app.quote.protocol.Timeframe.M1, 1)).thenReturn(java.util.List.of());
    assertThat(QuoteProcessor.lastSaved(klines, "EURUSD")).contains(new QualityGuard.Seed(new BigDecimal("1.15"), Instant.ofEpochSecond(start + 60)));
    assertThat(QuoteProcessor.lastSaved(klines, "GBPUSD")).isEmpty();
  }

  // ---- 11/30 复审：读启动基准失败时不能不经检查就接受第一条报价 ----

  @Test
  void 读启动基准失败_第一条报价不接受_进等确认_每5秒重读_读到以后按基准判断() {
    java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
    java.util.concurrent.atomic.AtomicBoolean dbDown = new java.util.concurrent.atomic.AtomicBoolean(true);
    QualityGuard g = new QualityGuard(BY_CLASS, sym -> "fx", ALWAYS_OPEN, sym -> {
      calls.incrementAndGet();
      if (dbDown.get()) throw new IllegalStateException("数据库连不上");
      return java.util.Optional.of(new QualityGuard.Seed(new BigDecimal("1.10001"), T0.minusSeconds(30)));
    });
    assertThat(g.evaluate(q("EURUSD", "1.13300", "1.13302", T0), T0)).as("读不到基准：不接受").isEqualTo(QuoteStatus.ABNORMAL);
    assertThat(g.held()).containsOnlyKeys("EURUSD");
    int afterFirst = calls.get();
    assertThat(g.evaluate(q("EURUSD", "1.10001", "1.10003", T0.plusSeconds(2)), T0.plusSeconds(2))).as("5 秒内不重读，照样不接受").isEqualTo(QuoteStatus.ABNORMAL);
    assertThat(calls.get()).isEqualTo(afterFirst);
    dbDown.set(false);
    Instant t = T0.plusSeconds(6);
    assertThat(g.evaluate(q("EURUSD", "1.13300", "1.13302", t), t)).as("重读到基准 1.10001：跳 3% 是异常").isEqualTo(QuoteStatus.ABNORMAL);
    Instant t2 = t.plusSeconds(1);
    assertThat(g.evaluate(q("EURUSD", "1.10010", "1.10012", t2), t2)).as("接近基准").isEqualTo(QuoteStatus.FRESH);
    assertThat(g.held()).isEmpty();
  }

  @Test
  void 读启动基准一直失败_管理员确认后对不上记一条继续等_再确认告警里的价格_接近它的报价当新基准() {
    QualityGuard g = new QualityGuard(BY_CLASS, sym -> "fx", ALWAYS_OPEN, sym -> {
      throw new IllegalStateException("数据库连不上");
    });
    assertThat(g.evaluate(q("EURUSD", "1.13300", "1.13302", T0), T0)).isEqualTo(QuoteStatus.ABNORMAL);
    assertThat(g.held().get("EURUSD")).isEqualByComparingTo("1.13301");
    // 先确认一次，下一条报价对不上：记一条"对不上"，继续等确认，确认作废
    assertThat(g.confirmRebase("EURUSD", T0, "server:ops")).isTrue();
    Instant t0 = T0.plusMillis(500);
    assertThat(g.evaluate(q("EURUSD", "1.20000", "1.20002", t0), t0)).isEqualTo(QuoteStatus.ABNORMAL);
    assertThat(g.confirmMismatches(T0)).singleElement().satisfies(r -> {
      assertThat(r.how()).isEqualTo("admin-mismatch");
      assertThat(r.from()).isEqualByComparingTo("1.13301");
      assertThat(r.to()).isEqualByComparingTo("1.20001");
      assertThat(r.by()).isEqualTo("server:ops");
    });
    assertThat(g.held().get("EURUSD")).isEqualByComparingTo("1.20001");
    assertThat(g.rebases(T0)).isEmpty();
    // 再确认告警里的新价格，接近它的报价当新基准
    assertThat(g.confirmRebase("EURUSD", t0, "server:ops")).isTrue();
    Instant t = T0.plusSeconds(1);
    assertThat(g.evaluate(q("EURUSD", "1.20010", "1.20012", t), t)).isEqualTo(QuoteStatus.FRESH);
    assertThat(g.rebases(T0)).singleElement().satisfies(r -> {
      assertThat(r.how()).isEqualTo("admin");
      assertThat(r.by()).isEqualTo("server:ops");
    });
    assertThat(g.held()).isEmpty();
  }

  // ---- 11/30 美股接 biquote（代币化价格 7×24 有价）：13:30 UTC 开盘的跳空按"跨过休市"自动重新起算 ----

  @Test
  void 美股_前一天收盘前最后一条到第二天纽约0930开盘_中间跨过休市_跳空6个百分点自动接受并记一条() {
    // 和迁移 V48 一样的美股时段：纽约时间周一到周五 09:30～16:00（12 月是冬令时：UTC 14:30～21:00）
    QuoteProperties stockGuard = new QuoteProperties("none", Duration.ofMillis(500), Duration.ofSeconds(5), Duration.ofMinutes(1), new BigDecimal("0.05"),
        new BigDecimal("0.10"), new BigDecimal("0.05"), Duration.ofSeconds(60),
        Map.of("stock", new QuoteProperties.Guard(new BigDecimal("0.01"), new BigDecimal("0.04"), new BigDecimal("0.06"))), Duration.ofMinutes(5));
    var cat = app.quote.catalog.TestCatalogs.v48();
    QualityGuard g = new QualityGuard(stockGuard, sym -> "stock", cat::isOpen);
    Instant mon = Instant.parse("2026-11-30T20:59:30Z");
    assertThat(cat.isOpen("AAPL", mon)).isTrue();
    assertThat(g.evaluate(q("AAPL", "359.46", "359.47", mon), mon)).isEqualTo(QuoteStatus.FRESH);
    // 休市时的报价不进质量守卫（报价主链路按交易时段先丢掉，MARKET_CLOSED），所以下一条就是周二开盘
    Instant tueOpen = Instant.parse("2026-12-01T14:30:00Z");
    assertThat(cat.isOpen("AAPL", tueOpen)).isTrue();
    assertThat(cat.isOpen("AAPL", Instant.parse("2026-12-01T13:30:00Z"))).as("冬天 UTC 13:30 还是盘前").isFalse();
    assertThat(g.evaluate(q("AAPL", "381.00", "381.01", tueOpen), tueOpen)).as("开盘跳空 6%，超过单次跳变 4%").isEqualTo(QuoteStatus.FRESH);
    assertThat(g.rebases(mon)).singleElement().satisfies(r -> assertThat(r.how()).isEqualTo("gap"));
    // 盘中再跳 6%：照常判异常
    Instant t = tueOpen.plusSeconds(1);
    assertThat(g.evaluate(q("AAPL", "404.00", "404.01", t), t)).isEqualTo(QuoteStatus.ABNORMAL);
  }

  // ---- 11/30（V48）：指数每天休市按纽约时间 17:00～18:00，跨过它的跳空自动重新起算（夏令时切换前后都对） ----

  static QualityGuard indexGuard() {
    QuoteProperties p = new QuoteProperties("none", Duration.ofMillis(500), Duration.ofSeconds(5), Duration.ofMinutes(1), new BigDecimal("0.05"),
        new BigDecimal("0.10"), new BigDecimal("0.05"), Duration.ofSeconds(60),
        Map.of("index", new QuoteProperties.Guard(new BigDecimal("0.005"), new BigDecimal("0.015"), new BigDecimal("0.03"))), Duration.ofMinutes(5));
    var cat = app.quote.catalog.TestCatalogs.v48();
    return new QualityGuard(p, sym -> "index", cat::isOpen);
  }

  @Test
  void 指数_每天休市后跳空2个百分点自动接受_冬天和夏天的休市时间不同也都对() {
    for (String[] c : new String[][] {{"2026-11-02T21:59:00Z", "2026-11-02T23:00:00Z"}, {"2027-03-15T20:59:00Z", "2027-03-15T22:00:00Z"},
        {"2026-10-30T19:59:00Z", "2026-11-01T23:00:00Z"}, {"2027-03-12T20:59:00Z", "2027-03-14T22:00:00Z"}}) {
      QualityGuard g = indexGuard();
      Instant before = Instant.parse(c[0]);
      Instant after = Instant.parse(c[1]);
      assertThat(g.evaluate(q("US30", "50000.0", "50001.0", before), before)).isEqualTo(QuoteStatus.FRESH);
      assertThat(g.evaluate(q("US30", "51000.0", "51001.0", after), after)).as(c[0] + " → " + c[1]).isEqualTo(QuoteStatus.FRESH);
      assertThat(g.rebases(before)).singleElement().satisfies(r -> assertThat(r.how()).isEqualTo("gap"));
    }
  }

  @Test
  void 指数_开市时段里断了一阵没跨休市_跳空照样等确认() {
    QualityGuard g = indexGuard();
    Instant before = Instant.parse("2026-11-02T15:00:00Z");
    Instant after = Instant.parse("2026-11-02T15:10:00Z");
    assertThat(g.evaluate(q("US30", "50000.0", "50001.0", before), before)).isEqualTo(QuoteStatus.FRESH);
    assertThat(g.evaluate(q("US30", "51000.0", "51001.0", after), after)).isEqualTo(QuoteStatus.ABNORMAL);
    assertThat(g.held()).containsOnlyKeys("US30");
  }
}
