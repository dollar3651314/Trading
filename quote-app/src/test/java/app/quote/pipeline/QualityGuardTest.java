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

  // ---- 12/01 审查 🟡1：按类别的阈值；异常的报价不记成基准 ----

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

  @Test
  void 情况a_5分钟以上根本没有报价进来_休市后跳空自动重新起算并记一条_没超阈值的不记() {
    QualityGuard g = byClass();
    g.evaluate(q("EURUSD", "1.10000", "1.10002", T0), T0);
    Instant monday = T0.plus(Duration.ofHours(49));
    assertThat(g.evaluate(q("EURUSD", "1.12000", "1.12002", monday), monday)).as("跳空 1.8%，中间没有任何报价").isEqualTo(QuoteStatus.FRESH);
    assertThat(g.rebases(T0)).singleElement().satisfies(r -> {
      assertThat(r.symbol()).isEqualTo("EURUSD");
      assertThat(r.how()).isEqualTo("gap");
      assertThat(r.to()).isEqualByComparingTo("1.12001");
    });
    g.evaluate(q("XAUUSD", "4170.0", "4170.4", T0), T0);
    Instant later = T0.plus(Duration.ofHours(1));
    assertThat(g.evaluate(q("XAUUSD", "4175.0", "4175.4", later), later)).isEqualTo(QuoteStatus.FRESH);
    assertThat(g.rebases(T0)).as("没超阈值的不算重新起算").hasSize(1);
    assertThat(g.held()).isEmpty();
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
  void 情况b_管理员确认后下一条报价当新基准_没在等确认的品种确认无效() {
    QualityGuard g = byClass();
    g.evaluate(q("EURUSD", "1.10000", "1.10002", T0), T0);
    g.evaluate(q("XAUUSD", "4170.0", "4170.4", T0), T0);
    Instant t = T0;
    for (int i = 1; i <= 301; i++) {
      t = T0.plusSeconds(i);
      g.evaluate(q("EURUSD", "1.20000", "1.20002", t), t);
    }
    assertThat(g.confirmRebase("XAUUSD", t, "server:ops")).as("XAUUSD 没在等确认").isFalse();
    assertThat(g.confirmRebase("EURUSD", t, "server:ops")).isTrue();
    assertThat(g.held()).isEmpty();
    assertThat(g.rebases(T0)).singleElement().satisfies(r -> {
      assertThat(r.how()).isEqualTo("admin");
      assertThat(r.by()).isEqualTo("server:ops");
      assertThat(r.from()).isEqualByComparingTo("1.10001");
    });
    Instant next = t.plusSeconds(1);
    assertThat(g.evaluate(q("EURUSD", "1.20000", "1.20002", next), next)).isEqualTo(QuoteStatus.FRESH);
    assertThat(g.confirmRebase("EURUSD", next, "server:ops")).as("确认过一次就不能再确认").isFalse();
  }
}
