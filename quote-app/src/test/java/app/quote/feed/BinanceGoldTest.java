package app.quote.feed;

import static app.quote.feed.FeedTestSupport.JSON;
import static app.quote.feed.FeedTestSupport.WAIT;
import static app.quote.feed.FeedTestSupport.await;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import app.quote.QuoteProperties;
import app.quote.catalog.QuoteSymbol;
import app.quote.catalog.SymbolCatalog;
import app.quote.health.AlertCheck;
import app.quote.pipeline.QuoteProcessor;
import app.quote.pipeline.RawQuote;
import app.quote.support.MutableClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * 11/30 Amos「黄金接币安」：黄金 XAUUSD 用币安 USDⓈ-M 永续 XAUUSDT 当主源（假的永续 WebSocket）；
 * 健康检查里永续单独一项 quote.binance-futures，现货仍是 quote.binance；永续断了这一项报异常，现货那一项不受影响。
 */
class BinanceGoldTest {

  static final String GOLD = "{\"stream\":\"xauusdt@bookTicker\",\"data\":{\"e\":\"bookTicker\",\"u\":1,\"s\":\"XAUUSDT\",\"b\":\"4170.53\",\"B\":\"2\","
      + "\"a\":\"4170.71\",\"A\":\"3\",\"T\":1792215450173,\"E\":1792215450175}}";

  FakeWsServer server;
  QuoteFeeds feeds;

  @AfterEach
  void tearDown() throws Exception {
    if (feeds != null) feeds.stop();
    if (server != null) server.close();
  }

  @Test
  void 黄金走币安永续主源_健康检查单独一项quote_binance_futures() throws Exception {
    server = new FakeWsServer();
    List<RawQuote> submitted = new CopyOnWriteArrayList<>();
    QuoteProcessor processor = mock(QuoteProcessor.class);
    org.mockito.Mockito.doAnswer(i -> submitted.add(i.getArgument(0))).when(processor).submit(any());
    SymbolCatalog catalog = mock(SymbolCatalog.class);
    when(catalog.get(anyString())).thenAnswer(i -> Optional.of(new QuoteSymbol(i.getArgument(0), "metal", 2, null)));
    when(catalog.isOpen(anyString(), any())).thenReturn(true);
    QuoteFeedsProperties props = new QuoteFeedsProperties("alltick", Duration.ofSeconds(10), Duration.ofSeconds(30), new BigDecimal("0.005"),
        Duration.ofSeconds(5), BigDecimal.ONE, Duration.ofSeconds(60), Duration.ofMillis(50), Duration.ofMillis(400), Duration.ofSeconds(30), null, null,
        new QuoteFeedsProperties.Binance(true, server.baseUrl(), true, server.url("/public"), Duration.ofMillis(200), 0, null),
        Map.of("XAUUSD", List.of("binance:futures:XAUUSDT", "alltick:fx:GOLD", "itick:forex:XAUUSD$GB"), "BTCUSD",
            List.of("binance:spot:BTCUSDT", "alltick:fx:BTCUSDT")));
    QuoteProperties market = new QuoteProperties("simulated", Duration.ofMillis(500), Duration.ofSeconds(5), Duration.ofMinutes(1), new BigDecimal("0.05"),
        new BigDecimal("0.10"), new BigDecimal("0.05"), Duration.ofSeconds(60));
    QuoteRouter router = new QuoteRouter(market, props, processor, catalog, new MutableClock(), new SimpleMeterRegistry());
    assertThat(router.subscriptions().get("binance")).containsEntry("futures", List.of("XAUUSDT")).containsEntry("spot", List.of("BTCUSDT"));
    assertThat(router.symbolsOf("binance", "futures")).containsExactly("XAUUSD");

    feeds = new QuoteFeeds(router, props, JSON, new SimpleMeterRegistry());
    feeds.start();
    FakeWsServer.Conn fut = server.awaitConnection("/public/stream", 1, WAIT);
    FakeWsServer.Conn spot = server.awaitConnection("/stream", 1, WAIT);
    assertThat(fut.query).isEqualTo("streams=xauusdt@bookTicker");
    fut.send(GOLD);
    await("黄金的价进了主链路", () -> !submitted.isEmpty());
    assertThat(submitted.getFirst().symbol()).isEqualTo("XAUUSD");
    assertThat(submitted.getFirst().bid()).isEqualByComparingTo("4170.53");
    assertThat(router.current("XAUUSD")).contains(new QuoteSource("binance", "primary"));
    spot.send(BinanceFeedTest.SPOT_SAMPLE);

    QuoteFeedAlert alert = new QuoteFeedAlert(feeds, router, catalog, props, java.time.Clock.systemUTC());
    await("两项都正常", () -> {
      Map<String, AlertCheck.Item> m = byName(alert.evaluate());
      return m.containsKey("quote.binance-futures") && m.get("quote.binance-futures").ok() && m.containsKey("quote.binance") && m.get("quote.binance").ok();
    });
    AlertCheck.Item f = byName(alert.evaluate()).get("quote.binance-futures");
    assertThat(f.detail()).contains("futures 1 个品种").doesNotContain("spot");
    assertThat(byName(alert.evaluate()).get("quote.binance").detail()).contains("spot 1 个品种").doesNotContain("futures");

    // 永续断了、一直连不上：quote.binance-futures 报异常，现货那一项照常
    server.rejectStatus = 451;
    fut.kill();
    await("永续那一项报异常", () -> !byName(alert.evaluate()).get("quote.binance-futures").ok());
    assertThat(byName(alert.evaluate()).get("quote.binance-futures").detail()).contains("futures 连接");
    assertThat(byName(alert.evaluate()).get("quote.binance").ok()).isTrue();
  }

  static Map<String, AlertCheck.Item> byName(List<AlertCheck.Item> items) {
    Map<String, AlertCheck.Item> m = new java.util.LinkedHashMap<>();
    for (AlertCheck.Item i : items) m.put(i.name(), i);
    return m;
  }
}
