package app.quote.feed;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import app.quote.QuoteProperties;
import app.quote.catalog.QuoteSymbol;
import app.quote.catalog.SymbolCatalog;
import app.quote.health.AlertCheck;
import app.quote.pipeline.QuoteProcessor;
import app.quote.support.MutableClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 11/30 Amos 批准的路由和安全措施（假报价，直接调 {@link QuoteRouter#onQuote} / {@link QuoteRouter#onStale}，时钟手动拨）：
 * 加密货币币安主、biquote 备；黄金 biquote 主、币安永续备（偏差过大切备源）；外汇只有 biquote（过期暂停开仓、参考价粗校验）。
 */
class BiquoteRoutingTest {

  static final Map<String, List<String>> ROUTES = Map.of(
      "BTCUSD", List.of("binance:spot:BTCUSDT", "biquote:hub:BTCUSD", "alltick:fx:BTCUSDT", "itick:crypto:BTCUSDT$BA"),
      "XAUUSD", List.of("biquote:hub:XAUUSD", "binance:futures:XAUUSDT", "alltick:fx:GOLD", "itick:forex:XAUUSD$GB"),
      "EURUSD", List.of("biquote:hub:EURUSD", "alltick:fx:EURUSD", "itick:forex:EURUSD$GB"),
      "GBPUSD", List.of("biquote:hub:GBPUSD", "alltick:fx:GBPUSD", "itick:forex:GBPUSD$GB"));

  MutableClock clock;
  QuoteProcessor processor;
  SymbolCatalog catalog;

  @BeforeEach
  void setUp() {
    clock = new MutableClock();
    processor = mock(QuoteProcessor.class);
    catalog = mock(SymbolCatalog.class);
    when(catalog.get(anyString())).thenReturn(Optional.empty());
    spec("BTCUSD", "crypto", 1);
    spec("XAUUSD", "metal", 2);
    spec("EURUSD", "fx", 5);
    spec("GBPUSD", "fx", 5);
    when(catalog.isOpen(anyString(), any())).thenReturn(true);
  }

  void spec(String code, String category, int digits) {
    when(catalog.get(code)).thenReturn(Optional.of(new QuoteSymbol(code, category, digits, null)));
  }

  /** 和 quote.yml 一样的保护参数：外汇、贵金属 5 秒过期暂停开仓；贵金属 5 秒切备源、偏差 0.4% 切备源；EURUSD 对币安 EURUSDT 粗校验 1% */
  static QuoteFeedsProperties props(boolean biquote, boolean binance) {
    QuoteFeedsProperties.Policies policies = new QuoteFeedsProperties.Policies(Map.of(
        "fx", new QuoteFeedsProperties.Policy(Duration.ofSeconds(5), null, null, null, null, Duration.ofSeconds(20)),
        "METAL", new QuoteFeedsProperties.Policy(Duration.ofSeconds(5), Duration.ofSeconds(5), new BigDecimal("0.004"), "switch", new BigDecimal("0.002"),
            Duration.ofSeconds(20))), null);
    return new QuoteFeedsProperties("alltick", Duration.ofSeconds(10), Duration.ofSeconds(30), new BigDecimal("0.005"), Duration.ofSeconds(5), BigDecimal.ONE,
        Duration.ofSeconds(60), null, null, null, null, null,
        new QuoteFeedsProperties.Binance(binance, "ws://127.0.0.1:1", true, "ws://127.0.0.1:1/public", null, 0, null), ROUTES,
        new QuoteFeedsProperties.Biquote(biquote, null, false, null), policies,
        List.of(new QuoteFeedsProperties.ReferenceCheck("EURUSD", "binance:spot:EURUSDT", new BigDecimal("0.01"))));
  }

  QuoteRouter router(QuoteFeedsProperties p) {
    QuoteProperties market = new QuoteProperties("live", Duration.ofMillis(500), Duration.ofSeconds(5), Duration.ofMinutes(1), new BigDecimal("0.05"),
        new BigDecimal("0.10"), new BigDecimal("0.05"), Duration.ofSeconds(60));
    return new QuoteRouter(market, p, processor, catalog, clock, new SimpleMeterRegistry());
  }

  static BigDecimal d(String s) {
    return new BigDecimal(s);
  }

  @Test
  void 订阅_biquote一条hub连接_外汇黄金加密货币备源_参考价订阅币安EURUSDT() {
    QuoteRouter r = router(props(true, true));
    assertThat(r.subscriptions().get("biquote")).containsOnlyKeys("hub");
    assertThat(r.subscriptions().get("biquote").get("hub")).containsExactlyInAnyOrder("BTCUSD", "XAUUSD", "EURUSD", "GBPUSD");
    assertThat(r.subscriptions().get("binance")).containsEntry("futures", List.of("XAUUSDT"));
    assertThat(r.subscriptions().get("binance").get("spot")).containsExactlyInAnyOrder("BTCUSDT", "EURUSDT");
    // alltick、itick 没 token：不订阅
    assertThat(r.subscriptions()).containsOnlyKeys("biquote", "binance");
  }

  @Test
  void biquote关着时_外汇没有真实源_黄金币安永续主_参考价不订阅() {
    QuoteRouter r = router(props(false, true));
    assertThat(r.subscriptions()).containsOnlyKeys("binance");
    assertThat(r.subscriptions().get("binance").get("spot")).containsExactly("BTCUSDT");
    assertThat(r.current("EURUSD")).isEmpty();
    r.onQuote("binance", "XAUUSDT", d("4170.53"), d("4170.71"), null);
    assertThat(r.current("XAUUSD")).contains(new QuoteSource("binance", "primary"));
    assertThat(r.referenceCount()).isZero();
  }

  @Test
  void 加密货币_币安断了10秒切到biquote_恢复30秒后切回币安() {
    QuoteRouter r = router(props(true, true));
    r.onQuote("binance", "BTCUSDT", d("68000.1"), d("68000.3"), null);
    r.onQuote("biquote", "BTCUSD", d("68000.0"), d("68000.4"), null);
    assertThat(r.current("BTCUSD")).contains(new QuoteSource("binance", "primary"));
    clock.advance(Duration.ofSeconds(11));
    r.onQuote("biquote", "BTCUSD", d("68001.0"), d("68001.4"), null);
    assertThat(r.current("BTCUSD")).contains(new QuoteSource("biquote", "backup"));
    for (int i = 0; i <= 31; i++) {
      r.onQuote("binance", "BTCUSDT", d("68002.1"), d("68002.3"), null);
      r.onQuote("biquote", "BTCUSD", d("68002.0"), d("68002.4"), null);
      clock.advance(Duration.ofSeconds(1));
    }
    assertThat(r.current("BTCUSD")).contains(new QuoteSource("binance", "primary"));
  }

  @Test
  void 黄金_biquote断了5秒就切币安永续_按贵金属的failover() {
    QuoteRouter r = router(props(true, true));
    r.onQuote("biquote", "XAUUSD", d("4170.50"), d("4170.80"), null);
    r.onQuote("binance", "XAUUSDT", d("4171.00"), d("4171.20"), null);
    assertThat(r.current("XAUUSD")).contains(new QuoteSource("biquote", "primary"));
    clock.advance(Duration.ofSeconds(6));
    r.onQuote("binance", "XAUUSDT", d("4171.00"), d("4171.20"), null);
    assertThat(r.current("XAUUSD")).contains(new QuoteSource("binance", "backup"));
  }

  /** 黄金一秒一组报价：币安永续中间价 base（每秒微动，避免触发价格冻结），biquote 比它高 dev（例如 0.0041 = 0.41%） */
  void gold(QuoteRouter r, int i, String dev) {
    BigDecimal base = d("4171.10").add(d("0.01").multiply(BigDecimal.valueOf(i)));
    BigDecimal bq = base.multiply(BigDecimal.ONE.add(d(dev))).setScale(2, java.math.RoundingMode.HALF_UP);
    r.onQuote("biquote", "XAUUSD", bq.subtract(d("0.15")), bq.add(d("0.15")), null);
    r.onQuote("binance", "XAUUSDT", base.subtract(d("0.10")), base.add(d("0.10")), null);
  }

  @Test
  void 黄金_偏差超过千分之四按策略切到币安永续_不暂停开仓_告警_偏差期间不切回() {
    QuoteRouter r = router(props(true, true));
    gold(r, 0, "0.0001");
    assertThat(r.current("XAUUSD")).contains(new QuoteSource("biquote", "primary"));
    assertThat(r.deviationSwitched()).isEmpty();
    clock.advance(Duration.ofSeconds(1));
    gold(r, 1, "0.007");
    assertThat(r.current("XAUUSD")).contains(new QuoteSource("binance", "backup"));
    assertThat(r.deviationSwitched()).singleElement().asString().contains("XAUUSD → binance");
    assertThat(r.deviations()).isEmpty();
    verify(processor, never()).setDeviationPaused(anyString(), anyBoolean());
    verify(processor, never()).setOpenPaused(anyString(), anyString(), anyBoolean());
    // 偏差期间主源一直有新价也不切回
    for (int i = 2; i < 42; i++) {
      clock.advance(Duration.ofSeconds(1));
      gold(r, i, "0.007");
    }
    assertThat(r.current("XAUUSD")).contains(new QuoteSource("binance", "backup"));
  }

  @Test
  void 黄金_偏差回落后还要连续30秒低于千分之二才切回_30秒内仍用备源() {
    QuoteRouter r = router(props(true, true));
    gold(r, 0, "0.0001");
    clock.advance(Duration.ofSeconds(1));
    gold(r, 1, "0.007");
    assertThat(r.current("XAUUSD")).contains(new QuoteSource("binance", "backup"));
    // 回落到 0.1%：biquote 一直在报价（它自己的"连续正常"计时从没断过），也要再等 30 秒
    for (int i = 2; i < 31; i++) {
      clock.advance(Duration.ofSeconds(1));
      gold(r, i, "0.001");
      assertThat(r.current("XAUUSD")).as("回落后第 %d 秒", i - 1).contains(new QuoteSource("binance", "backup"));
    }
    assertThat(r.deviationSwitched()).as("切换状态还在").hasSize(1);
    for (int i = 31; i < 34; i++) {
      clock.advance(Duration.ofSeconds(1));
      gold(r, i, "0.001");
    }
    assertThat(r.current("XAUUSD")).contains(new QuoteSource("biquote", "primary"));
    assertThat(r.deviationSwitched()).isEmpty();
  }

  @Test
  void 黄金_偏差在千分之四附近来回_不来回切换_中途超过千分之二就重新计时() {
    QuoteRouter r = router(props(true, true));
    gold(r, 0, "0.0001");
    String[] devs = {"0.0041", "0.0039", "0.0041", "0.0035", "0.0039", "0.0025"};
    java.util.List<String> seen = new java.util.ArrayList<>();
    for (int i = 1; i <= 90; i++) {
      clock.advance(Duration.ofSeconds(1));
      gold(r, i, devs[i % devs.length]);
      seen.add(r.current("XAUUSD").orElseThrow().feed());
    }
    int firstBackup = seen.indexOf("binance");
    assertThat(firstBackup).as("第一次超过 0.4% 就切").isGreaterThanOrEqualTo(0);
    assertThat(seen.subList(firstBackup, seen.size())).as("之后一直用备源，不来回切").containsOnly("binance");
    // 偏差先降到 0.15% 待 20 秒，又跳到 0.25%（高于切回阈值）：重新计时
    for (int i = 91; i <= 110; i++) {
      clock.advance(Duration.ofSeconds(1));
      gold(r, i, "0.0015");
    }
    clock.advance(Duration.ofSeconds(1));
    gold(r, 111, "0.0025");
    for (int i = 112; i <= 135; i++) {
      clock.advance(Duration.ofSeconds(1));
      gold(r, i, "0.0015");
    }
    assertThat(r.current("XAUUSD")).as("重新计时后还不到 30 秒").contains(new QuoteSource("binance", "backup"));
    for (int i = 136; i <= 145; i++) {
      clock.advance(Duration.ofSeconds(1));
      gold(r, i, "0.0015");
    }
    assertThat(r.current("XAUUSD")).contains(new QuoteSource("biquote", "primary"));
  }

  @Test
  void 黄金_偏差切换期间币安永续断了_回到biquote但暂停开仓并告警_币安回来后恢复用备源并恢复开仓() {
    QuoteRouter r = router(props(true, true));
    gold(r, 0, "0.0001");
    clock.advance(Duration.ofSeconds(1));
    gold(r, 1, "0.007");
    assertThat(r.current("XAUUSD")).contains(new QuoteSource("binance", "backup"));
    // 币安永续不再推，biquote 照常推（偏差没解决）
    BigDecimal bq = d("4200.00");
    for (int i = 2; i <= 7; i++) {
      clock.advance(Duration.ofSeconds(1));
      bq = bq.add(d("0.01"));
      r.onQuote("biquote", "XAUUSD", bq, bq.add(d("0.30")), null);
    }
    assertThat(r.current("XAUUSD")).as("备源断了超过 5 秒：回到主源，状态是暂停开仓").contains(new QuoteSource("biquote", "deviation"));
    verify(processor).setOpenPaused("XAUUSD", "deviation-unresolved", true);
    assertThat(r.deviationUnresolved()).singleElement().asString().startsWith("XAUUSD");
    assertThat(r.deviationSwitched()).as("偏差切换的状态还在").hasSize(1);
    // 告警项
    QuoteFeeds feeds = mock(QuoteFeeds.class);
    QuoteFeed a = mock(QuoteFeed.class);
    when(a.name()).thenReturn("biquote");
    when(a.status()).thenReturn(List.of());
    QuoteFeed b = mock(QuoteFeed.class);
    when(b.name()).thenReturn("binance");
    when(b.status()).thenReturn(List.of());
    when(feeds.feeds()).thenReturn(List.of(a, b));
    Map<String, AlertCheck.Item> m = BinanceGoldTest.byName(new QuoteFeedAlert(feeds, r, catalog, props(true, true), clock).evaluate());
    assertThat(m.get("quote.deviation-unresolved").ok()).isFalse();
    // 币安回来，偏差还在：切回备源、恢复开仓
    clock.advance(Duration.ofSeconds(1));
    gold(r, 8, "0.007");
    assertThat(r.current("XAUUSD")).contains(new QuoteSource("binance", "backup"));
    verify(processor).setOpenPaused("XAUUSD", "deviation-unresolved", false);
    assertThat(r.deviationUnresolved()).isEmpty();
  }

  @Test
  void 质量守卫问另一家认不认同_备源或参考价在阈值内才算() {
    QuoteRouter r = router(props(true, true));
    verify(processor).setRebaseConfirmer(org.mockito.ArgumentMatchers.any());
    r.onQuote("biquote", "XAUUSD", d("4170.50"), d("4170.80"), null);
    r.onQuote("binance", "XAUUSDT", d("4171.00"), d("4171.20"), null);
    assertThat(r.independentAgrees("XAUUSD", d("4180"))).as("和币安永续差 0.2%，在 0.4% 以内").isTrue();
    assertThat(r.independentAgrees("XAUUSD", d("4200"))).as("差 0.7%").isFalse();
    r.onQuote("biquote", "EURUSD", d("1.16001"), d("1.16003"), null);
    r.onQuote("binance", "EURUSDT", d("1.1600"), d("1.1602"), null);
    assertThat(r.independentAgrees("EURUSD", d("1.165"))).as("参考价 1% 以内").isTrue();
    assertThat(r.independentAgrees("EURUSD", d("1.20"))).isFalse();
    assertThat(r.independentAgrees("GBPUSD", d("1.30"))).as("没有备源也没有参考价").isFalse();
    clock.advance(Duration.ofSeconds(10));
    assertThat(r.independentAgrees("XAUUSD", d("4171"))).as("另一家没有新价不算").isFalse();
  }

  @Test
  void 外汇黄金_价格冻结超过20秒暂停开仓_价格一动就恢复_加密货币不检查() {
    QuoteRouter r = router(props(true, true));
    for (int i = 0; i <= 21; i++) {
      r.onQuote("biquote", "EURUSD", d("1.16001"), d("1.16003"), null); // 一直在推，但价格不变
      r.onQuote("binance", "BTCUSDT", d("68000.1"), d("68000.3"), null);
      if (i < 21) clock.advance(Duration.ofSeconds(1));
    }
    r.checkStaleAll();
    verify(processor).setOpenPaused("EURUSD", "stale", true);
    verify(processor, never()).setOpenPaused(org.mockito.ArgumentMatchers.eq("BTCUSD"), anyString(), anyBoolean());
    assertThat(r.stalePaused()).anyMatch(x -> x.startsWith("EURUSD"));
    r.onQuote("biquote", "EURUSD", d("1.16002"), d("1.16004"), null);
    verify(processor).setOpenPaused("EURUSD", "stale", false);
  }

  @Test
  void 外汇_超过5秒没新价暂停开仓_有新价恢复_休市不算() {
    QuoteRouter r = router(props(true, true));
    r.onQuote("biquote", "EURUSD", d("1.16001"), d("1.16003"), null);
    r.checkStaleAll();
    verify(processor, never()).setOpenPaused("EURUSD", "stale", true);
    clock.advance(Duration.ofSeconds(6));
    r.checkStaleAll();
    verify(processor).setOpenPaused("EURUSD", "stale", true);
    assertThat(r.current("EURUSD")).contains(new QuoteSource("biquote", "deviation"));
    assertThat(r.stalePaused()).anyMatch(s -> s.startsWith("EURUSD"));
    r.onQuote("biquote", "EURUSD", d("1.16002"), d("1.16004"), null);
    verify(processor).setOpenPaused("EURUSD", "stale", false);
    assertThat(r.current("EURUSD")).contains(new QuoteSource("biquote", "primary"));
    assertThat(r.stalePaused()).noneMatch(s -> s.startsWith("EURUSD"));
    // 休市时没有新价不算过期
    clearInvocations(processor);
    when(catalog.isOpen(org.mockito.ArgumentMatchers.eq("EURUSD"), any())).thenReturn(false);
    clock.advance(Duration.ofMinutes(10));
    r.checkStaleAll();
    verify(processor, never()).setOpenPaused("EURUSD", "stale", true);
  }

  @Test
  void 加密货币没配stale_pause_after_不做过期暂停() {
    QuoteRouter r = router(props(true, true));
    r.onQuote("binance", "BTCUSDT", d("68000.1"), d("68000.3"), null);
    clock.advance(Duration.ofSeconds(30));
    r.checkStaleAll();
    verify(processor, never()).setOpenPaused(org.mockito.ArgumentMatchers.eq("BTCUSD"), anyString(), anyBoolean());
  }

  @Test
  void biquote标了stale_外汇暂停开仓_黄金立即切币安永续_恢复后取消() {
    QuoteRouter r = router(props(true, true));
    r.onQuote("biquote", "EURUSD", d("1.16001"), d("1.16003"), null);
    r.onQuote("biquote", "XAUUSD", d("4170.50"), d("4170.80"), null);
    r.onQuote("binance", "XAUUSDT", d("4171.00"), d("4171.20"), null);
    r.onStale("biquote", "EURUSD", true);
    verify(processor).setOpenPaused("EURUSD", "stale", true);
    r.onStale("biquote", "XAUUSD", true);
    assertThat(r.current("XAUUSD")).contains(new QuoteSource("binance", "backup"));
    verify(processor, never()).setOpenPaused("XAUUSD", "stale", true); // 币安永续有新价：照常开仓
    r.onStale("biquote", "EURUSD", false);
    r.onQuote("biquote", "EURUSD", d("1.16002"), d("1.16004"), null);
    verify(processor).setOpenPaused("EURUSD", "stale", false);
  }

  @Test
  void 外汇参考价_EURUSD和币安EURUSDT偏差超过1个百分点暂停开仓_回落恢复_其他外汇不受影响() {
    QuoteRouter r = router(props(true, true));
    r.onQuote("biquote", "EURUSD", d("1.16001"), d("1.16003"), null);
    r.onQuote("binance", "EURUSDT", d("1.1600"), d("1.1602"), null);
    verify(processor, never()).setOpenPaused(anyString(), org.mockito.ArgumentMatchers.eq("reference"), anyBoolean());
    assertThat(r.referenceDeviations()).isEmpty();
    r.onQuote("biquote", "EURUSD", d("1.18001"), d("1.18003"), null); // 约 1.7%
    verify(processor).setOpenPaused("EURUSD", "reference", true);
    assertThat(r.referenceDeviations()).singleElement().asString().startsWith("EURUSD 对 binance");
    assertThat(r.current("EURUSD")).contains(new QuoteSource("biquote", "deviation"));
    r.onQuote("binance", "EURUSDT", d("1.1800"), d("1.1802"), null);
    verify(processor).setOpenPaused("EURUSD", "reference", false);
    assertThat(r.current("GBPUSD")).contains(new QuoteSource("biquote", "primary"));
    // 参考价的代码不会被当成品种报价交给主链路
    verify(processor, never()).submit(org.mockito.ArgumentMatchers.argThat(q -> !q.symbol().equals("EURUSD")));
  }

  @Test
  void 告警项_偏差切换_过期暂停_参考价() {
    QuoteRouter r = router(props(true, true));
    QuoteFeeds feeds = mock(QuoteFeeds.class);
    QuoteFeed bq = mock(QuoteFeed.class);
    when(bq.name()).thenReturn("biquote");
    when(bq.status()).thenReturn(List.of(new QuoteFeed.ChannelStatus("hub", QuoteFeed.State.CONNECTED, 4, null, null, 0, null)));
    when(bq.lastQuoteAt()).thenReturn(java.time.Instant.now());
    QuoteFeed bn = mock(QuoteFeed.class);
    when(bn.name()).thenReturn("alltick");
    when(bn.status()).thenReturn(List.of());
    when(feeds.feeds()).thenReturn(List.of(bq, bn));
    QuoteFeedsProperties p = props(true, true);
    QuoteFeedAlert alert = new QuoteFeedAlert(feeds, r, catalog, p, clock);
    Map<String, AlertCheck.Item> m = BinanceGoldTest.byName(alert.evaluate());
    assertThat(m).containsKeys("quote.biquote", "quote.deviation-switch", "quote.stale-pause", "quote.reference");
    assertThat(m.get("quote.biquote").ok()).isTrue();

    r.onQuote("biquote", "XAUUSD", d("4200.00"), d("4200.40"), null);
    r.onQuote("binance", "XAUUSDT", d("4171.00"), d("4171.20"), null);
    r.onQuote("biquote", "EURUSD", d("1.18001"), d("1.18003"), null);
    r.onQuote("binance", "EURUSDT", d("1.1600"), d("1.1602"), null);
    r.onStale("biquote", "GBPUSD", true);
    m = BinanceGoldTest.byName(alert.evaluate());
    assertThat(m.get("quote.deviation-switch").ok()).isFalse();
    assertThat(m.get("quote.deviation-switch").detail()).contains("XAUUSD");
    assertThat(m.get("quote.reference").ok()).isFalse();
    assertThat(m.get("quote.reference").detail()).contains("EURUSD");
    assertThat(m.get("quote.stale-pause").ok()).isFalse();
    assertThat(m.get("quote.stale-pause").detail()).contains("GBPUSD");
  }

  @Test
  void 保护参数_品种优先于类别优先于全局_on_deviation只认pause和switch() {
    QuoteFeedsProperties p = new QuoteFeedsProperties(null, Duration.ofSeconds(10), null, new BigDecimal("0.005"), null, null, null, null, null, null, null, null,
        null, Map.of(), null, new QuoteFeedsProperties.Policies(
            Map.of("metal", new QuoteFeedsProperties.Policy(Duration.ofSeconds(5), Duration.ofSeconds(5), new BigDecimal("0.004"), "switch", null, null)),
            Map.of("xagusd", new QuoteFeedsProperties.Policy(null, null, new BigDecimal("0.008"), null, null, null))), null);
    QuoteFeedsProperties.Policy silver = p.policy("XAGUSD", "metal");
    assertThat(silver.maxDeviation()).isEqualByComparingTo("0.008");
    assertThat(silver.failoverAfter()).isEqualTo(Duration.ofSeconds(5));
    assertThat(silver.switchOnDeviation()).isTrue();
    QuoteFeedsProperties.Policy eur = p.policy("EURUSD", "fx");
    assertThat(eur.stalePauseAfter()).isEqualTo(Duration.ZERO);
    assertThat(eur.failoverAfter()).isEqualTo(Duration.ofSeconds(10));
    assertThat(eur.maxDeviation()).isEqualByComparingTo("0.005");
    assertThat(eur.switchOnDeviation()).isFalse();
    assertThatThrownBy(() -> new QuoteFeedsProperties.Policy(null, null, null, "ignore", null, null)).hasMessageContaining("pause 或 switch");
  }

  @Test
  void 参考价的源写错或和品种代码重复时启动失败() {
    QuoteFeedsProperties bad = new QuoteFeedsProperties("alltick", null, null, null, null, null, null, null, null, null, null, null,
        new QuoteFeedsProperties.Binance(true, "ws://127.0.0.1:1", false, null, null, 0, null), ROUTES, new QuoteFeedsProperties.Biquote(true, null, false, null), null,
        List.of(new QuoteFeedsProperties.ReferenceCheck("EURUSD", "biquote:hub:GBPUSD", null)));
    assertThatThrownBy(() -> router(bad)).hasMessageContaining("已经用在别的品种");
    QuoteFeedsProperties unknown = new QuoteFeedsProperties("alltick", null, null, null, null, null, null, null, null, null, null, null, null, ROUTES,
        new QuoteFeedsProperties.Biquote(true, null, false, null), null, List.of(new QuoteFeedsProperties.ReferenceCheck("EURUSD", "nope:x:EURUSD", null)));
    assertThatThrownBy(() -> router(unknown)).hasMessageContaining("不认识的报价源");
  }
}
