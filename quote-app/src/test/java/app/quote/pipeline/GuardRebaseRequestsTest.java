package app.quote.pipeline;

import static org.assertj.core.api.Assertions.assertThat;

import app.quote.health.AlertCheck;
import app.quote.support.FixedClockConfig;
import app.quote.support.MutableClock;
import app.quote.support.QuoteAppTest;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

/**
 * 11/30 PR #63 复审：情况 (b)（报价一直被判成异常）只有管理员确认才重新起算——服务器命令在报价库写请求，报价服务处理后写回结果；
 * 告警项 quote.guard-hold.<品种>（等确认）、quote.guard-rebase.<品种>（重新起算过）；11/30 起每个品种单独一项。
 */
@QuoteAppTest
@Import(FixedClockConfig.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class GuardRebaseRequestsTest {

  @Autowired QuoteProcessor processor;
  @Autowired GuardRebaseRequests requests;
  GuardAlert alert;
  @Autowired JdbcTemplate jdbc;
  @Autowired Clock clock;

  @org.junit.jupiter.api.BeforeEach
  void noSavedPrice() {
    // 11/30 起重启后用最后保存的 K 线当基准：清掉以前跑测试留下的 USDCHF K 线，第一条报价当基准
    jdbc.update("DELETE FROM market_kline WHERE symbol = 'USDCHF'");
  }

  @AfterEach
  void clean() {
    jdbc.update("DELETE FROM quote_guard_rebase_request");
    jdbc.update("DELETE FROM market_kline WHERE symbol IN ('USDCHF', 'USDCAD', 'US30', 'GBPCHF', 'CHFJPY', 'CADJPY')");
    ((MutableClock) clock).reset();
  }

  QuoteStatus push(String bid) {
    BigDecimal b = new BigDecimal(bid);
    return processor.process(new RawQuote("USDCHF", b, b.add(new BigDecimal("0.00002")), clock.instant()));
  }

  long request(String symbol) {
    jdbc.update("INSERT INTO quote_guard_rebase_request (symbol, requested_by, reason, created_at) VALUES (?, 'server:ops', '核对过新价位', UTC_TIMESTAMP(3))", symbol);
    return jdbc.queryForObject("SELECT MAX(id) FROM quote_guard_rebase_request", Long.class);
  }

  String result(long id) {
    return jdbc.queryForObject("SELECT result FROM quote_guard_rebase_request WHERE id = ?", String.class, id);
  }

  AlertCheck.Item item(String name) {
    if (alert == null) alert = new GuardAlert(processor, clock); // 测试里没有真实报价源，Spring 里的那个不出告警项
    return alert.evaluate().stream().filter(i -> i.name().equals(name)).findFirst().orElseThrow();
  }

  /** 每个品种单独一项以后，没出过事的品种没有这一项 */
  boolean okOrAbsent(String name) {
    if (alert == null) alert = new GuardAlert(processor, clock);
    return alert.evaluate().stream().filter(i -> i.name().equals(name)).allMatch(AlertCheck.Item::ok);
  }

  @Test
  void 一直被判异常超过5分钟_告警等确认_管理员确认告警里的价格_对不上继续等_对上才重新起算_没在等确认和没有的品种不改() {
    assertThat(push("0.88000")).isEqualTo(QuoteStatus.FRESH);
    long early = request("USDCHF");
    requests.poll();
    assertThat(result(early)).as("还没在等确认").isEqualTo("NOT_HELD");
    for (int i = 0; i < 301; i++) {
      ((MutableClock) clock).advance(Duration.ofSeconds(1));
      assertThat(push("0.95000")).isEqualTo(QuoteStatus.ABNORMAL);
    }
    assertThat(item("quote.guard-hold.USDCHF").ok()).isFalse();
    assertThat(item("quote.guard-hold.USDCHF").detail()).contains("USDCHF").contains("sudo trading quote-rebase");
    assertThat(okOrAbsent("quote.guard-rebase.USDCHF")).isTrue();

    long nope = request("NOPE");
    long ok = request("USDCHF");
    requests.poll();
    assertThat(result(nope)).isEqualTo("NOT_FOUND");
    assertThat(result(ok)).as("接受确认（确认的是告警里显示的 0.95001）").isEqualTo("CONFIRMED");
    assertThat(item("quote.guard-hold.USDCHF").ok()).as("要等下一条报价对上").isFalse();
    // 下一条报价对不上确认的价格：继续等确认、告警
    ((MutableClock) clock).advance(Duration.ofSeconds(1));
    assertThat(push("1.05000")).isEqualTo(QuoteStatus.ABNORMAL);
    assertThat(item("quote.guard-confirm-mismatch.USDCHF").ok()).isFalse();
    assertThat(item("quote.guard-confirm-mismatch.USDCHF").detail()).contains("USDCHF").contains("0.95001").contains("1.05001");
    assertThat(item("quote.guard-hold.USDCHF").detail()).contains("1.05001");
    assertThat(okOrAbsent("quote.guard-rebase.USDCHF")).isTrue();
    // 再确认，下一条对得上
    long ok2 = request("USDCHF");
    requests.poll();
    assertThat(result(ok2)).isEqualTo("CONFIRMED");
    ((MutableClock) clock).advance(Duration.ofSeconds(1));
    assertThat(push("1.05000")).as("对上确认的价格，当新基准").isEqualTo(QuoteStatus.FRESH);
    assertThat(item("quote.guard-hold.USDCHF").ok()).isTrue();
    assertThat(item("quote.guard-rebase.USDCHF").ok()).isFalse();
    assertThat(item("quote.guard-rebase.USDCHF").detail()).contains("USDCHF").contains("管理员确认").contains("server:ops");
    // 1 小时以后告警项恢复
    ((MutableClock) clock).advance(Duration.ofMinutes(61));
    assertThat(item("quote.guard-rebase.USDCHF").ok()).isTrue();
    assertThat(item("quote.guard-confirm-mismatch.USDCHF").ok()).isTrue();
  }

  @Test
  void 重启后_第一次见到的品种用库里最后一根1分钟K线的收盘价当基准_第一条超出阈值的报价是异常() {
    jdbc.update("DELETE FROM market_kline WHERE symbol = 'USDCAD'");
    long open = clock.instant().getEpochSecond() / 60 * 60 - 120;
    jdbc.update("INSERT INTO market_kline (symbol, timeframe, open_time, open, high, low, close, ticks) VALUES ('USDCAD', '1m', ?, 1.40000, 1.40100, 1.39900, 1.40050, 5)",
        open);
    BigDecimal far = new BigDecimal("1.45000");
    assertThat(processor.process(new RawQuote("USDCAD", far, far.add(new BigDecimal("0.00002")), clock.instant())))
        .as("比保存的 1.4005 高 3.5%，不再不经检查就接受").isEqualTo(QuoteStatus.ABNORMAL);
    BigDecimal near = new BigDecimal("1.40100");
    assertThat(processor.process(new RawQuote("USDCAD", near, near.add(new BigDecimal("0.00002")), clock.instant()))).isEqualTo(QuoteStatus.FRESH);
  }

  @Test
  void 美股在交易时段以外的报价直接丢掉_MARKET_CLOSED_不进质量守卫() {
    // 测试时钟是 2026-10-14（周三）10:00 UTC：美股（13:30–20:00）没开盘；biquote 的美股是 7×24 有价，这时来的报价不用
    BigDecimal b = new BigDecimal("359.46");
    assertThat(processor.process(new RawQuote("AAPL", b, b.add(new BigDecimal("0.01")), clock.instant()))).isEqualTo(QuoteStatus.MARKET_CLOSED);
    // 指数、原油（周日 22:00 到周五 21:00）这时开市
    BigDecimal i = new BigDecimal("50995.5");
    assertThat(processor.process(new RawQuote("US30", i, i.add(new BigDecimal("0.9")), clock.instant()))).isNotEqualTo(QuoteStatus.MARKET_CLOSED);
  }
  QuoteStatus pushAt(String sym, String bid, String spread, java.time.Instant t) {
    BigDecimal b = new BigDecimal(bid);
    return processor.process(new RawQuote(sym, b, b.add(new BigDecimal(spread)), t));
  }

  /** 价格在两个值之间来回（一直不变超过 1 分钟会被判成没有报价 NO_QUOTE） */
  static String wiggle(String a, String b, int i) {
    return i % 2 == 0 ? a : b;
  }

  /**
   * 11/30 测试环境：14 个外汇对进了等确认，告警邮件只列了先进来的 6 个。现在每个品种单独一项：后进来的品种有自己的告警项；
   * 一个品种恢复后它那一项变成正常（还在，AlertMonitor 才会发恢复邮件），别的品种照样异常。用别的测试没用过的品种（质量守卫的状态在内存里、跨测试）
   */
  @Test
  void 每个品种单独一项告警_后进等确认的品种有自己的项_一个恢复不影响别的品种的项() {
    jdbc.update("DELETE FROM market_kline WHERE symbol IN ('GBPCHF', 'CHFJPY')");
    assertThat(pushAt("GBPCHF", "1.09920", "0.00030", clock.instant())).isEqualTo(QuoteStatus.FRESH);
    assertThat(pushAt("CHFJPY", "191.600", "0.030", clock.instant())).isEqualTo(QuoteStatus.FRESH);
    for (int i = 0; i < 301; i++) {
      ((MutableClock) clock).advance(Duration.ofSeconds(1));
      assertThat(pushAt("GBPCHF", wiggle("1.16000", "1.16010", i), "0.00030", clock.instant())).isEqualTo(QuoteStatus.ABNORMAL);
      assertThat(pushAt("CHFJPY", wiggle("191.600", "191.610", i), "0.030", clock.instant())).isEqualTo(QuoteStatus.FRESH);
    }
    assertThat(item("quote.guard-hold.GBPCHF").ok()).isFalse();
    assertThat(okOrAbsent("quote.guard-hold.CHFJPY")).as("CHFJPY 正常").isTrue();
    // CHFJPY 后来也一直被判异常：它有自己的一项（以前只是改了那一项的说明，不发邮件）
    for (int i = 0; i < 301; i++) {
      ((MutableClock) clock).advance(Duration.ofSeconds(1));
      pushAt("GBPCHF", wiggle("1.16000", "1.16010", i), "0.00030", clock.instant());
      assertThat(pushAt("CHFJPY", wiggle("205.000", "205.010", i), "0.030", clock.instant())).isEqualTo(QuoteStatus.ABNORMAL);
    }
    assertThat(item("quote.guard-hold.CHFJPY").ok()).isFalse();
    assertThat(item("quote.guard-hold.CHFJPY").detail()).contains("CHFJPY").doesNotContain("GBPCHF");
    assertThat(item("quote.guard-hold.GBPCHF").ok()).isFalse();
    // GBPCHF 管理员确认、恢复：它那一项还在、变成正常；CHFJPY 照样异常
    long ok = request("GBPCHF");
    requests.poll();
    assertThat(result(ok)).isEqualTo("CONFIRMED");
    ((MutableClock) clock).advance(Duration.ofSeconds(1));
    assertThat(pushAt("GBPCHF", "1.16005", "0.00030", clock.instant())).isEqualTo(QuoteStatus.FRESH);
    assertThat(item("quote.guard-hold.GBPCHF").ok()).as("恢复以后这一项还在（发恢复邮件）").isTrue();
    assertThat(item("quote.guard-hold.CHFJPY").ok()).isFalse();
    assertThat(item("quote.guard-rebase.GBPCHF").ok()).isFalse();
    assertThat(okOrAbsent("quote.guard-rebase.CHFJPY")).isTrue();
  }

  /**
   * 11/30 问题 3：点差太大、时间戳差太多、买卖倒挂一类的拒绝在质量守卫"等确认"之前就返回，永远不会进等确认、也没有告警。
   * 现在：开市、一直收到报价、超过 5 分钟没有一条正常、又不在等确认里 → quote.not-fresh.<品种>；有一条正常就恢复
   */
  @Test
  void 一直收到报价但超过5分钟没有正常报价_比如时间戳一直差太多_单独告警_来了正常报价就恢复() {
    jdbc.update("DELETE FROM market_kline WHERE symbol = 'CADJPY'");
    assertThat(pushAt("CADJPY", "111.600", "0.025", clock.instant())).isEqualTo(QuoteStatus.FRESH);
    for (int i = 0; i < 299; i++) {
      ((MutableClock) clock).advance(Duration.ofSeconds(1));
      assertThat(pushAt("CADJPY", wiggle("111.600", "111.610", i), "0.025", clock.instant().minusSeconds(30))).as("报价源的时钟慢了 30 秒")
          .isEqualTo(QuoteStatus.STALE);
    }
    assertThat(okOrAbsent("quote.not-fresh.CADJPY")).as("还没满 5 分钟").isTrue();
    ((MutableClock) clock).advance(Duration.ofSeconds(2));
    pushAt("CADJPY", "111.600", "0.025", clock.instant().minusSeconds(30));
    assertThat(item("quote.not-fresh.CADJPY").ok()).isFalse();
    assertThat(item("quote.not-fresh.CADJPY").detail()).contains("CADJPY").contains("STALE");
    assertThat(okOrAbsent("quote.guard-hold.CADJPY")).as("不在等确认里，以前没有任何告警").isTrue();
    // 点差太大也一样（换成点差，计时不重新开始）
    ((MutableClock) clock).advance(Duration.ofSeconds(1));
    assertThat(pushAt("CADJPY", "111.600", "5.000", clock.instant())).isEqualTo(QuoteStatus.ABNORMAL);
    assertThat(item("quote.not-fresh.CADJPY").detail()).contains("ABNORMAL");
    // 来了一条正常报价：恢复（这一项还在，发恢复邮件）
    ((MutableClock) clock).advance(Duration.ofSeconds(1));
    assertThat(pushAt("CADJPY", "111.610", "0.025", clock.instant())).isEqualTo(QuoteStatus.FRESH);
    assertThat(item("quote.not-fresh.CADJPY").ok()).isTrue();
    // 断了（1 分钟以上没有报价）：不算这一项（报价断了别的告警管）
    ((MutableClock) clock).advance(Duration.ofSeconds(1));
    pushAt("CADJPY", "111.600", "5.000", clock.instant());
    ((MutableClock) clock).advance(Duration.ofMinutes(10));
    assertThat(item("quote.not-fresh.CADJPY").ok()).isTrue();
  }
}
