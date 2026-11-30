package app.quote.feed;

import static app.quote.feed.FeedTestSupport.WAIT;
import static app.quote.feed.FeedTestSupport.await;
import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * biquote（11/30）：微软官方 SignalR Java 客户端连本地的假 hub（JSON 协议：握手 {@code {"protocol":"json","version":1}} 回 {@code {}}，
 * 消息以 0x1E 结尾；跳过 negotiate 直接走 WebSocket）。
 */
class BiquoteFeedTest {

  static final String RS = "\u001e";

  FakeWsServer server;
  BiquoteFeed feed;

  @AfterEach
  void tearDown() throws Exception {
    if (feed != null) feed.close();
    if (server != null) server.close();
  }

  /** 记下报价和 stale 标记 */
  static final class Sink implements QuoteSink {
    final FeedTestSupport.Recorder quotes = new FeedTestSupport.Recorder();
    final BlockingQueue<String> stale = new LinkedBlockingQueue<>();

    @Override
    public void onQuote(String feed, String code, BigDecimal bid, BigDecimal ask, Instant time) {
      quotes.onQuote(feed, code, bid, ask, time);
    }

    @Override
    public void onStale(String feed, String code, boolean s) {
      stale.add(feed + ":" + code + ":" + s);
    }

    FeedTestSupport.Got next() throws InterruptedException {
      return quotes.next();
    }

    FeedTestSupport.Got none() throws InterruptedException {
      return quotes.none();
    }
  }

  static String tick(String symbol, String bid, String ask, String extra) {
    return "{\"type\":1,\"target\":\"ReceiveTick\",\"arguments\":[{\"symbol\":\"" + symbol + "\",\"bid\":" + bid + ",\"ask\":" + ask + ",\"mid\":0,"
        + "\"timestamp\":\"2026-11-30T08:00:01.250Z\",\"source\":\"x\"" + extra + "}]}" + RS;
  }

  QuoteFeedsProperties props() {
    return props(null);
  }

  QuoteFeedsProperties props(Duration silent) {
    String hub = "http://127.0.0.1:" + server.baseUrl().substring(server.baseUrl().lastIndexOf(':') + 1) + "/hubs/tick";
    return new QuoteFeedsProperties("alltick", Duration.ofSeconds(10), Duration.ofSeconds(30), new BigDecimal("0.005"), Duration.ofSeconds(5), BigDecimal.ONE,
        Duration.ofSeconds(60), Duration.ofMillis(50), Duration.ofMillis(400), Duration.ofSeconds(30), null, null, null, Map.of(),
        new QuoteFeedsProperties.Biquote(true, hub, true, silent), null, null);
  }

  @Test
  void 连上后订阅_收到ReceiveTick交给路由_stale不当新价_断线重连后重新订阅() throws Exception {
    server = new FakeWsServer();
    server.onMessage = (c, m) -> {
      if (m.contains("\"protocol\":\"json\"")) c.send("{}" + RS);
    };
    Sink sink = new Sink();
    feed = new BiquoteFeed(props(), Map.of("hub", List.of("XAUUSD", "eurusd")), sink, new SimpleMeterRegistry());
    feed.start();

    FakeWsServer.Conn c = server.awaitConnection("/hubs/tick", 1, WAIT);
    String sub = c.nextContaining("\"Subscribe\"", WAIT);
    assertThat(sub).contains("\"type\":1").contains("[[\"EURUSD\",\"XAUUSD\"]]");
    await("连接状态是已连接", () -> feed.status().getFirst().state() == QuoteFeed.State.CONNECTED);

    // 11/30：订阅后服务器推一次各代码的状态；不认识的代码记下来（并写警告日志）
    c.send("{\"type\":1,\"target\":\"ReceiveSubscriptionState\",\"arguments\":[[{\"symbol\":\"EURUSD\",\"state\":\"closed\",\"quoteAgeSeconds\":12.5,"
        + "\"seeded\":true},{\"symbol\":\"XAUUSD\",\"state\":\"unknown\",\"seeded\":false}]]}" + RS);
    await("收到订阅状态", () -> feed.unknownCodes().equals(List.of("XAUUSD")));

    c.send(tick("XAUUSD", "4170.53", "4170.71", ""));
    FeedTestSupport.Got g = sink.next();
    assertThat(g.feed()).isEqualTo("biquote");
    assertThat(g.code()).isEqualTo("XAUUSD");
    assertThat(g.bid()).isEqualByComparingTo("4170.53");
    assertThat(g.ask()).isEqualByComparingTo("4170.71");
    assertThat(g.time()).isEqualTo(Instant.parse("2026-11-30T08:00:01.250Z"));
    assertThat(feed.lastQuoteAt()).isNotNull();

    // 数据商标了过期：不当新价，通知路由一次；之后正常报价时取消
    c.send(tick("EURUSD", "1.16001", "1.16003", ",\"stale\":true,\"quoteAgeSeconds\":42.5"));
    assertThat(sink.stale.poll(WAIT.toMillis(), TimeUnit.MILLISECONDS)).isEqualTo("biquote:EURUSD:true");
    c.send(tick("EURUSD", "1.16001", "1.16003", ",\"stale\":true"));
    assertThat(sink.none()).isNull();
    assertThat(feed.staleCodes()).containsExactly("EURUSD");
    c.send(tick("EURUSD", "1.16002", "1.16004", ",\"stale\":false,\"quoteAgeSeconds\":0.2"));
    assertThat(sink.stale.poll(WAIT.toMillis(), TimeUnit.MILLISECONDS)).isEqualTo("biquote:EURUSD:false");
    assertThat(sink.next().code()).isEqualTo("EURUSD");

    // 买卖价不合法的忽略
    c.send(tick("XAUUSD", "0", "4170.71", ""));
    assertThat(sink.none()).isNull();

    // 断线：自己重连，并且重新订阅（订阅不会跟着重连恢复）
    c.kill();
    FakeWsServer.Conn c2 = server.awaitConnection("/hubs/tick", 2, WAIT);
    assertThat(c2.nextContaining("\"Subscribe\"", WAIT)).contains("[[\"EURUSD\",\"XAUUSD\"]]");
    await("重连后已连接", () -> feed.status().getFirst().state() == QuoteFeed.State.CONNECTED);
    assertThat(feed.status().getFirst().reconnects()).isPositive();
    c2.send(tick("XAUUSD", "4171.00", "4171.20", ""));
    assertThat(sink.next().bid()).isEqualByComparingTo("4171.00");
  }

  @Test
  void hub连不上时状态是没连上_一直按退避重连() throws Exception {
    server = new FakeWsServer();
    server.rejectStatus = 503;
    feed = new BiquoteFeed(props(), Map.of("hub", List.of("EURUSD")), new Sink(), new SimpleMeterRegistry());
    feed.start();
    await("重连了几次", () -> server.handshakes.get() >= 3);
    assertThat(feed.status().getFirst().state()).isNotEqualTo(QuoteFeed.State.CONNECTED);
    assertThat(feed.status().getFirst().lastError()).isNotBlank();
  }

  @Test
  void 时间戳_带时区_不带时区按UTC_解析不了为空() {
    assertThat(BiquoteFeed.time("2026-11-30T08:00:01Z")).isEqualTo(Instant.parse("2026-11-30T08:00:01Z"));
    assertThat(BiquoteFeed.time("2026-11-30T16:00:01+08:00")).isEqualTo(Instant.parse("2026-11-30T08:00:01Z"));
    assertThat(BiquoteFeed.time("2026-11-30T08:00:01.5")).isEqualTo(Instant.parse("2026-11-30T08:00:01.500Z"));
    assertThat(BiquoteFeed.time("x")).isNull();
    assertThat(BiquoteFeed.time(null)).isNull();
  }

  @Test
  void 没有要订阅的代码时不连接() {
    feed = new BiquoteFeed(new QuoteFeedsProperties(null, null, null, null, null, null, null, null, null, null, null, null, null, Map.of(),
        new QuoteFeedsProperties.Biquote(true, "http://127.0.0.1:1/hubs/tick", true, null), null, null), Map.of(), new Sink(), new SimpleMeterRegistry());
    feed.start();
    assertThat(feed.status()).isEmpty();
  }

  @Test
  void 连着但不推_开市时超过silent_reconnect_after没有tick就主动重连并重新订阅_休市不管() throws Exception {
    server = new FakeWsServer();
    server.onMessage = (c, m) -> {
      if (m.contains("\"protocol\":\"json\"")) c.send("{}" + RS);
    };
    java.util.concurrent.atomic.AtomicBoolean open = new java.util.concurrent.atomic.AtomicBoolean(false);
    feed = new BiquoteFeed(props(Duration.ofMillis(400)), Map.of("hub", List.of("EURUSD")), new Sink(), new SimpleMeterRegistry(), now -> open.get());
    feed.start();
    FakeWsServer.Conn c = server.awaitConnection("/hubs/tick", 1, WAIT);
    assertThat(c.nextContaining("\"Subscribe\"", WAIT)).isNotNull();
    // 休市：一直不推也不重连
    Thread.sleep(1200);
    assertThat(server.handshakes.get()).isEqualTo(1);
    // 开市了还是不推：主动断开、重连、重新订阅
    open.set(true);
    FakeWsServer.Conn c2 = server.awaitConnection("/hubs/tick", 2, WAIT);
    assertThat(c2.nextContaining("\"Subscribe\"", WAIT)).contains("EURUSD");
    assertThat(feed.status().getFirst().lastError()).contains("没有推送");
    // 有推送就不再重连
    await("重连后已连接", () -> feed.status().getFirst().state() == QuoteFeed.State.CONNECTED);
    int before = server.handshakes.get();
    FakeWsServer.Conn cur = server.awaitConnection("/hubs/tick", before, WAIT);
    long end = System.nanoTime() + 1_500_000_000L;
    while (System.nanoTime() < end) {
      cur.send(tick("EURUSD", "1.16001", "1.16003", ""));
      Thread.sleep(100);
    }
    assertThat(server.handshakes.get()).isEqualTo(before);
  }
}
