package app.quote.open;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;

import app.quote.feed.QuoteRouter;
import app.quote.license.LicenseRegistry;
import app.quote.feed.QuoteSource;
import app.quote.pipeline.QuoteProcessor;
import app.quote.pipeline.RawQuote;
import app.quote.stream.QuoteStream;
import app.quote.support.FixedClockConfig;
import app.quote.support.MutableClock;
import app.quote.support.QuoteAppTest;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;

/**
 * Amos 2026-11-17"授权检查彻底关掉"：报价模式 live（在用真实数据）+ FX_QUOTE_LICENSE_ENFORCE 用默认值时，授权检查不启用——
 * 库里一条授权登记都没有，报价照样 tradable=true（能开仓），总开关打开后外部 Key 照样拿到没有转售授权的品种。
 * 不设 quote.license.enforce（用 quote.yml 的默认值）；报价源用 mock 的路由给出（不连任何真实报价源）。
 */
@QuoteAppTest
@Import(FixedClockConfig.class)
@TestPropertySource(properties = "quote.market.source=live")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class LicenseOffLiveTest {

  @LocalServerPort int port;
  @Autowired LicenseRegistry registry;
  @Autowired QuoteProcessor processor;
  @Autowired QuoteStream stream;
  @Autowired OpenSettings settings;
  @Autowired JdbcTemplate jdbc;
  @Autowired Clock clock;
  @Autowired app.quote.QuoteProperties quote;
  @Autowired app.quote.feed.QuoteFeedsProperties feeds;
  @MockitoBean QuoteRouter router;

  OpenClient c;

  /**
   * 每个品种现在在用的源（测试里改这里，不在测试中途重新 when(router.current(...))）。12/01 CI 偶发失败：后台线程（报价推送、对外 WebSocket）
   * 同时在调 router.current，Mockito 的 when(...).thenReturn(...) 会把新的返回值绑到别的线程那次调用上（推断：Mockito 的"待打桩调用"是整个替身共用的），
   * 切回币安以后 BTCUSD 还是 biquote。只在 @BeforeEach 打一次桩，返回值从这个线程安全的表里取
   */
  final java.util.Map<String, QuoteSource> current = new java.util.concurrent.ConcurrentHashMap<>();

  @BeforeEach
  void setUp() {
    c = new OpenClient(port, clock);
    current.clear();
    org.mockito.Mockito.doAnswer(inv -> Optional.of(current.getOrDefault(inv.<String>getArgument(0), new QuoteSource("alltick", "primary")))).when(router)
        .current(anyString());
  }

  @AfterEach
  void clean() {
    jdbc.update("DELETE FROM quote_api_key");
    jdbc.update("DELETE FROM quote_client");
    jdbc.update("DELETE FROM quote_open_setting");
    jdbc.update("DELETE FROM quote_source_license");
    settings.reload();
    registry.reload();
    ((MutableClock) clock).reset();
  }

  void push(String symbol) {
    BigDecimal b = new BigDecimal("1.08000");
    processor.process(new RawQuote(symbol, b, b.add(new BigDecimal("0.00010")), clock.instant()));
  }

  @Test
  void live加默认值_没有任何授权登记_报价能开仓_外部Key拿到全部品种() throws Exception {
    assertThat(LicenseRegistry.realData(quote, feeds)).as("报价模式 live = 在用真实数据").isTrue();
    assertThat(registry.enforced()).as("默认不检查").isFalse();
    assertThat(registry.all()).as("一条授权登记都没有").isEmpty();

    push("BTCUSD");
    push("ETHUSD");
    assertThat(stream.latest("BTCUSD").orElseThrow().tradable()).as("没有交易用途授权也能开仓").isTrue();
    assertThat(stream.latest("ETHUSD").orElseThrow().tradable()).isTrue();

    Key k = externalKey("授权关闭测试");
    Set<String> codes = symbols(k);
    assertThat(codes).as("没有转售授权的品种外部 Key 也拿得到（加密货币；外汇、贵金属见下一个用例）").contains("BTCUSD", "ETHUSD");
    var q = c.call(k.id, k.secret, "GET", "/v1/quotes?symbols=BTCUSD,ETHUSD");
    assertThat(q.status()).isEqualTo(200);
    assertThat(q.body().path("items")).hasSize(2);
  }

  @Test
  void 外汇贵金属一律不给外部Key_不管现在用哪家源_列表报价K线推送都没有_内部测试Key照常() throws Exception {
    push("EURUSD");
    push("XAUUSD");
    push("BTCUSD");
    Key k = externalKey("外汇不对外测试");
    Set<String> codes = symbols(k);
    assertThat(codes).contains("BTCUSD").doesNotContain("EURUSD", "GBPUSD", "XAUUSD", "XAGUSD");
    // 11/30 起指数、原油、美股也由 biquote 报价：同样不给外部 Key
    assertThat(codes).doesNotContain("US30", "NAS100", "GER40", "JPN225", "XTIUSD", "XBRUSD", "AAPL", "TSLA", "AMZN");
    var q = c.call(k.id, k.secret, "GET", "/v1/quotes?symbols=EURUSD,XAUUSD,BTCUSD");
    assertThat(q.body().path("items")).hasSize(1);
    assertThat(q.body().path("unavailable").toString()).contains("EURUSD").contains("XAUUSD");
    assertThat(c.call(k.id, k.secret, "GET", "/v1/klines?symbol=XAUUSD&tf=1m").body().toString()).contains("SYMBOL_NOT_AVAILABLE");
    try (OpenClient.Ws ws = c.connect(k.id, k.secret)) {
      waitFor(() -> !ws.of("hello").isEmpty());
      ws.send("{\"op\":\"subscribe\",\"symbols\":[\"EURUSD\",\"XAUUSD\",\"BTCUSD\"]}");
      waitFor(() -> !ws.of("subscribed").isEmpty());
      assertThat(ws.of("subscribed").getFirst().path("symbols").toString()).isEqualTo("[\"BTCUSD\"]");
      assertThat(ws.of("error").getFirst().path("symbols").toString()).contains("EURUSD").contains("XAUUSD");
      push("EURUSD");
      push("XAUUSD");
      push("BTCUSD");
      waitFor(() -> ws.quotes("BTCUSD").size() >= 2);
      assertThat(ws.quotes("EURUSD")).isEmpty();
      assertThat(ws.quotes("XAUUSD")).isEmpty();
    }
    // 11/30：指数、原油、美股的报价、K 线、推送同样拿不到
    push("US30");
    push("XTIUSD");
    push("AAPL");
    var q2 = c.call(k.id, k.secret, "GET", "/v1/quotes?symbols=US30,XTIUSD,AAPL,BTCUSD");
    assertThat(q2.body().path("items")).hasSize(1);
    assertThat(q2.body().path("unavailable").toString()).contains("US30").contains("XTIUSD").contains("AAPL");
    assertThat(c.call(k.id, k.secret, "GET", "/v1/klines?symbol=AAPL&tf=1m").body().toString()).contains("SYMBOL_NOT_AVAILABLE");
    try (OpenClient.Ws ws = c.connect(k.id, k.secret)) {
      waitFor(() -> !ws.of("hello").isEmpty());
      ws.send("{\"op\":\"subscribe\",\"symbols\":[\"US30\",\"XTIUSD\",\"AAPL\",\"BTCUSD\"]}");
      waitFor(() -> !ws.of("subscribed").isEmpty());
      assertThat(ws.of("subscribed").getFirst().path("symbols").toString()).isEqualTo("[\"BTCUSD\"]");
      assertThat(ws.of("error").getFirst().path("symbols").toString()).contains("US30").contains("XTIUSD").contains("AAPL");
      push("US30");
      push("AAPL");
      push("BTCUSD");
      waitFor(() -> ws.quotes("BTCUSD").size() >= 2);
      assertThat(ws.quotes("US30")).isEmpty();
      assertThat(ws.quotes("AAPL")).isEmpty();
    }
    // 内部测试 Key 不受影响（staging-e2e 用它查 EURUSD）
    var cl = c.internal("POST", "/internal/open/clients", "{\"name\":\"内部" + System.nanoTime() + "\",\"email\":\"dev@example.com\",\"note\":\"测试\"}");
    var ik = c.internal("POST", "/internal/open/keys", "{\"clientId\":" + cl.body().path("id").asLong() + ",\"kind\":\"INTERNAL_TEST\",\"symbols\":[]}");
    var iq = c.call(ik.body().path("key").path("keyId").asString(), ik.body().path("secret").asString(), "GET", "/v1/quotes?symbols=EURUSD");
    assertThat(iq.body().path("items")).hasSize(1);
  }

  @Test
  void biquote条款不允许转发_加密货币正在用备源biquote时外部Key拿不到_授权检查关着也一样_切回后恢复() throws Exception {
    current.put("BTCUSD", new QuoteSource("biquote", "backup"));
    push("BTCUSD");
    push("ETHUSD");
    assertThat(stream.latest("BTCUSD").orElseThrow().tradable()).as("交易照常（条款允许商用、给自己的用户看）").isTrue();

    Key k = externalKey("biquote测试");
    assertThat(symbols(k)).contains("ETHUSD").doesNotContain("BTCUSD");
    var q = c.call(k.id, k.secret, "GET", "/v1/quotes?symbols=BTCUSD,ETHUSD");
    assertThat(q.body().path("items")).hasSize(1);
    assertThat(q.body().path("unavailable").toString()).contains("BTCUSD");
    assertThat(c.call(k.id, k.secret, "GET", "/v1/klines?symbol=BTCUSD&tf=1m").body().toString()).contains("SYMBOL_NOT_AVAILABLE");

    // 切回币安：自动恢复
    current.put("BTCUSD", new QuoteSource("binance", "primary"));
    assertThat(symbols(k)).contains("BTCUSD");
  }

  record Key(String id, String secret) {}

  /** 打开对外总开关，建一个外部 Key */
  Key externalKey(String name) throws Exception {
    var gate = c.internal("PUT", "/internal/open/gate", "{\"open\":true,\"amosApproved\":true,\"by\":\"owner\",\"reason\":\"测试\"}");
    assertThat(gate.status()).isEqualTo(200);
    var cl = c.internal("POST", "/internal/open/clients", "{\"name\":\"" + name + System.nanoTime() + "\",\"email\":\"dev@example.com\",\"note\":\"测试\"}");
    var k = c.internal("POST", "/internal/open/keys", "{\"clientId\":" + cl.body().path("id").asLong() + ",\"kind\":\"EXTERNAL\",\"symbols\":[]}");
    assertThat(k.status()).isEqualTo(200);
    return new Key(k.body().path("key").path("keyId").asString(), k.body().path("secret").asString());
  }

  Set<String> symbols(Key k) throws Exception {
    Set<String> codes = new HashSet<>();
    for (JsonNode s : c.call(k.id, k.secret, "GET", "/v1/symbols").body().path("items")) codes.add(s.path("code").asString());
    return codes;
  }

  static void waitFor(java.util.function.BooleanSupplier ok) throws InterruptedException {
    long end = System.nanoTime() + 10_000_000_000L;
    while (System.nanoTime() < end) {
      if (ok.getAsBoolean()) return;
      Thread.sleep(50);
    }
    throw new AssertionError("等了 10 秒还没有");
  }
}
