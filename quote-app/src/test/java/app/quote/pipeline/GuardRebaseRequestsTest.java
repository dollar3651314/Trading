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
 * 告警项 quote.guard-hold（等确认）、quote.guard-rebase（重新起算过）。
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
    jdbc.update("DELETE FROM market_kline WHERE symbol IN ('USDCHF', 'USDCAD', 'US30')");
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
    assertThat(item("quote.guard-hold").ok()).isFalse();
    assertThat(item("quote.guard-hold").detail()).contains("USDCHF").contains("sudo trading quote-rebase");
    assertThat(item("quote.guard-rebase").ok()).isTrue();

    long nope = request("NOPE");
    long ok = request("USDCHF");
    requests.poll();
    assertThat(result(nope)).isEqualTo("NOT_FOUND");
    assertThat(result(ok)).as("接受确认（确认的是告警里显示的 0.95001）").isEqualTo("CONFIRMED");
    assertThat(item("quote.guard-hold").ok()).as("要等下一条报价对上").isFalse();
    // 下一条报价对不上确认的价格：继续等确认、告警
    ((MutableClock) clock).advance(Duration.ofSeconds(1));
    assertThat(push("1.05000")).isEqualTo(QuoteStatus.ABNORMAL);
    assertThat(item("quote.guard-confirm-mismatch").ok()).isFalse();
    assertThat(item("quote.guard-confirm-mismatch").detail()).contains("USDCHF").contains("0.95001").contains("1.05001");
    assertThat(item("quote.guard-hold").detail()).contains("1.05001");
    assertThat(item("quote.guard-rebase").ok()).isTrue();
    // 再确认，下一条对得上
    long ok2 = request("USDCHF");
    requests.poll();
    assertThat(result(ok2)).isEqualTo("CONFIRMED");
    ((MutableClock) clock).advance(Duration.ofSeconds(1));
    assertThat(push("1.05000")).as("对上确认的价格，当新基准").isEqualTo(QuoteStatus.FRESH);
    assertThat(item("quote.guard-hold").ok()).isTrue();
    assertThat(item("quote.guard-rebase").ok()).isFalse();
    assertThat(item("quote.guard-rebase").detail()).contains("USDCHF").contains("管理员确认").contains("server:ops");
    // 1 小时以后告警项恢复
    ((MutableClock) clock).advance(Duration.ofMinutes(61));
    assertThat(item("quote.guard-rebase").ok()).isTrue();
    assertThat(item("quote.guard-confirm-mismatch").ok()).isTrue();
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
}
