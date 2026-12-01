package app.trading.telegram.bot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import app.trading.account.api.TelegramAccountApi;
import app.trading.account.api.TelegramAccountApi.TgAccount;
import app.trading.support.FixedClockConfig;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import app.trading.common.config.ConfigKey;
import app.trading.common.config.SystemConfig;

/**
 * 一次性链接模式（FX_TG_LOGIN_MODE=link，默认；11/28 Amos 定的做法，验收修复 5 补全）的机器人一侧：
 * <ul>
 *   <li>客户自己要菜单时（/start、/start open、/start open_<页面>、/start reauth、回调按钮）机器人发<b>一整套新菜单</b>：
 *       打开交易/行情/持仓/充值/提现<b>每个按钮都带自己的 60 秒一次性令牌</b>（{@code /tg-link#t=}，一次做一组，用掉一个同组的一起作废），
 *       点哪个都能登录并直达那一页；{@code open_<页面>} 指的那一页放第一个「进入持仓 ›」；</li>
 *   <li>机器人主动发的提醒照旧是<b>普通网址按钮、不带令牌</b>（{@code ?from=tg}），7 天内用过网页就直接进入；</li>
 *   <li>验收发现的死循环：退出后点普通按钮 → 「回到机器人继续」→ /start open_positions → 新菜单的「持仓」也要带令牌，登录后落在 /positions；</li>
 *   <li>旧消息上以前的回调按钮 {@code open:…}：给<b>点的人</b>（回调里的 from）发他自己的一整套新菜单，转发来的消息也拿不到别人的令牌；</li>
 *   <li>「退出所有网页会话」作废全部网页会话。</li>
 * </ul>
 * 本机假 Telegram，不连真实 Telegram。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(FixedClockConfig.class)
@DirtiesContext
@org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
class TelegramBotLinkModeTest {

  static final String TOKEN = "556000:LINKMODE-test-token-not-real";
  static final FakeTelegram tg;

  static {
    try {
      tg = new FakeTelegram(TOKEN, "TradingAssistTestBot");
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @DynamicPropertySource
  static void telegram(DynamicPropertyRegistry r) {
    r.add("trading.telegram.token", () -> TOKEN);
    r.add("trading.telegram.username", () -> "TradingAssistTestBot");
    r.add("trading.telegram.api-url", tg::url);
    r.add("trading.telegram.poll-timeout", () -> "1s");
    r.add("trading.telegram.per-chat-interval", () -> "0s");
    r.add("trading.telegram.web-url", () -> "https://trade.example.test/");
    // 不写 login-mode：默认就是 link
  }

  @AfterAll
  static void close() {
    tg.close();
  }

  @Autowired TelegramAccountApi accounts;
  @Autowired app.trading.account.api.AccountApi account;
  @Autowired SystemConfig config;
  @Autowired MockMvc mvc;
  @Autowired JdbcTemplate jdbc;
  @Autowired app.trading.notification.api.TelegramSender sender;

  @BeforeEach
  void open() {
    config.setBySystem(ConfigKey.TELEGRAM_ENABLED, "true", LocalDateTime.now());
  }

  static long newId() {
    return 7_000_000_000L + ThreadLocalRandom.current().nextLong(1_000_000_000L);
  }

  List<FakeTelegram.Call> sent(long chat, int n) throws InterruptedException {
    return tg.await("sendMessage", c -> c.body().path("chat_id").asString("").equals(String.valueOf(chat)), n, Duration.ofSeconds(15));
  }

  /** 一次性链接：#51 审查起网址里带页面键 ?p=positions（令牌过期后网页照样知道去哪一页） */
  static final Pattern LINK = Pattern.compile("^https://trade\\.example\\.test/tg-link(?:\\?p=[a-z]+)?#t=([A-Za-z0-9_-]{43})$");

  /** 键盘里每颗按钮：文字|回调数据，网址按钮写 url=网址 */
  static List<String> layout(tools.jackson.databind.JsonNode msgBody) {
    List<String> out = new ArrayList<>();
    for (tools.jackson.databind.JsonNode r : msgBody.path("reply_markup").path("inline_keyboard")) {
      for (tools.jackson.databind.JsonNode b : r) {
        out.add(b.path("text").asString("") + "|" + (b.has("url") ? "url=" + b.path("url").asString("") : b.path("callback_data").asString("")));
      }
    }
    return out;
  }

  static String token(List<String> layout) {
    return token(layout, UpdateHandler.TEXT_ENTER);
  }

  /** 文字为 text 的按钮里的一次性令牌（按钮必须是 /tg-link#t= 链接） */
  static String token(List<String> layout, String text) {
    for (String b : layout) {
      if (b.startsWith(text + "|url=")) {
        Matcher m = LINK.matcher(b.substring((text + "|url=").length()));
        assertThat(m.matches()).as(b).isTrue();
        return m.group(1);
      }
    }
    throw new AssertionError("没有「" + text + "」：" + layout);
  }

  /** 新菜单里进网页的五个按钮都是带令牌的链接，第一个是 first */
  static void assertFreshMenu(List<String> menu, String first) {
    assertThat(menu.getFirst()).startsWith(first + "|url=");
    for (String text : List.of("打开交易", "行情", "持仓", "充值", "提现")) {
      String label = first.equals("进入" + (text.equals("打开交易") ? "交易" : text) + " ›") ? first : text;
      assertThat(LINK.matcher(menu.stream().filter(b -> b.startsWith(label + "|url=")).findFirst().orElseThrow(() -> new AssertionError(label + "：" + menu))
          .substring((label + "|url=").length())).matches()).as(label).isTrue();
    }
    assertThat(menu).noneMatch(b -> b.contains("?from=tg") || b.contains("login_url") || b.contains("open:"));
    assertThat(menu).contains("冻结提现|wdfreeze", "当前网页会话|sessions", "退出所有网页会话|logoutall");
    // 每个按钮的网址都带自己那一页的键
    for (String[] k : new String[][] {{"行情", "markets"}, {"持仓", "positions"}, {"充值", "assets"}, {"提现", "withdraw"}}) {
      String label = first.startsWith("进入" + k[0]) ? first : k[0];
      assertThat(menu).anyMatch(b -> b.startsWith(label + "|url=https://trade.example.test/tg-link?p=" + k[1] + "#t="));
    }
    // 「打开交易」（排第一个时是「进入交易 ›」）带 ?p=trade
    String trade = first.equals(UpdateHandler.TEXT_ENTER) ? UpdateHandler.TEXT_ENTER : "打开交易";
    assertThat(menu).anyMatch(b -> b.startsWith(trade + "|url=https://trade.example.test/tg-link?p=trade#t="));
  }

  MockHttpServletResponse redeem(String token) throws Exception {
    return mvc.perform(post("/api/tg/link").contentType(MediaType.APPLICATION_JSON).content("{\"token\":\"" + token + "\"}")).andReturn().getResponse();
  }

  @Test
  void 平时的_start也发带令牌的新菜单_五个按钮各一个令牌同一组_主动提醒仍是普通网址() throws Exception {
    long id = newId();
    TgAccount a = accounts.openAccount(id, null);
    tg.push(tg.text(id, null, "/start"));
    FakeTelegram.Call m = sent(id, 1).getFirst();
    List<String> menu = layout(m.body());
    assertFreshMenu(menu, UpdateHandler.TEXT_ENTER);
    // 12/01 加固 D：主菜单带 60 秒令牌，不能转发、不能保存（Bot API sendMessage 的 protect_content）
    assertThat(m.body().path("protect_content").asBoolean(false)).as("主菜单 protect_content").isTrue();
    // 11/30 Amos 生产反馈：不再解释 60 秒、只能用一次、7 天；客户号是对外的 8 位客户号（C128）
    assertThat(m.body().path("text").asString("")).isEqualTo("客户号 " + account.customerCode(a.userId()) + "。").doesNotContain("60 秒").doesNotContain("7 天").doesNotContain("#" + a.userId());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_tg_link_token WHERE user_id = ?", Integer.class, a.userId())).as("一页一个令牌").isEqualTo(5);
    assertThat(jdbc.queryForObject("SELECT COUNT(DISTINCT group_id) FROM account_tg_link_token WHERE user_id = ? AND group_id IS NOT NULL", Integer.class, a.userId()))
        .as("同一组").isEqualTo(1);

    sender.send(a.userId(), "成交提醒：EURUSD 买入 0.1 手", app.trading.notification.api.TelegramSender.Priority.NORMAL, "/positions?pid=9", null);
    FakeTelegram.Call notice = sent(id, 2).get(1);
    assertThat(layout(notice.body())).containsExactly("查看|url=https://trade.example.test/positions?pid=9&from=tg");
    assertThat(notice.body().path("protect_content").asBoolean(false)).as("带网页链接的提醒也 protect_content").isTrue();
    sender.send(a.userId(), "资金到账", app.trading.notification.api.TelegramSender.Priority.NORMAL, null, null);
    assertThat(sent(id, 3).get(2).body().has("protect_content")).as("不带链接的消息不加（客户可以转发给客服）").isFalse();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_tg_link_token WHERE user_id = ?", Integer.class, a.userId())).as("提醒不做令牌").isEqualTo(5);
  }

  @Test
  void start_open_每个按钮的令牌直达自己那页_换会话7天_用掉一个同组其余一起作废() throws Exception {
    long id = newId();
    TgAccount a = accounts.openAccount(id, null);
    tg.push(tg.text(id, null, "/start open"));
    FakeTelegram.Call m = sent(id, 1).getFirst();
    List<String> menu = layout(m.body());
    assertThat(m.body().path("text").asString("")).isEqualTo("客户号 " + account.customerCode(a.userId()) + "。");
    assertFreshMenu(menu, UpdateHandler.TEXT_ENTER);
    String trade = token(menu);
    String markets = token(menu, "行情");
    MockHttpServletResponse r = redeem(markets);
    assertThat(r.getContentAsString()).as("点「行情」落在行情页").isEqualTo("{\"next\":\"/markets\"}");
    assertThat(r.getHeader("Set-Cookie")).contains("Max-Age=604800");
    assertThat(mvc.perform(get("/api/me/session").cookie(r.getCookie("fx_session"))).andReturn().getResponse().getContentAsString())
        .contains("\"customerCode\":\"" + account.customerCode(a.userId()) + "\"").contains("\"fromTelegram\":true");
    assertThat(redeem(markets).getContentAsString()).as("只能用一次").contains("TG_LOGIN_EXPIRED");
    assertThat(redeem(trade).getContentAsString()).as("同一套菜单的其余令牌一起作废").contains("TG_LOGIN_EXPIRED");
    assertThat(redeem(token(menu, "提现")).getContentAsString()).contains("TG_LOGIN_EXPIRED");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_tg_link_token WHERE token_hash = ?", Integer.class, markets)).as("库里不存原值").isZero();

    // 每一页的令牌各自指向自己那页（新发一套，逐个试一个就作废其余，所以每次重发）
    int k = 1;
    for (String[] p : new String[][] {{"打开交易", "/trade"}, {"持仓", "/positions"}, {"充值", "/assets"}, {"提现", "/assets/withdraw"}}) {
      tg.push(tg.text(id, null, "/start open"));
      k++;
      List<String> again = layout(sent(id, k).get(k - 1).body());
      String text = p[0].equals("打开交易") ? UpdateHandler.TEXT_ENTER : p[0];
      assertThat(redeem(token(again, text)).getContentAsString()).as(p[0]).isEqualTo("{\"next\":\"" + p[1] + "\"}");
    }

    // 安全事件后的深链接 /start reauth：不用重新授权时一样发带令牌的新菜单
    tg.push(tg.text(id, null, "/start reauth"));
    assertFreshMenu(layout(sent(id, k + 1).get(k).body()), UpdateHandler.TEXT_ENTER);
  }

  @Test
  void 死循环场景_退出后_start_open_positions_新菜单的持仓令牌登录并落在持仓页() throws Exception {
    long id = newId();
    TgAccount a = accounts.openAccount(id, null);
    // 先登录过，再「退出所有网页会话」——之后普通按钮（?from=tg）进网页没有会话，网页显示「回到机器人继续」，深链接 /start open_positions
    tg.push(tg.text(id, null, "/start"));
    MockHttpServletResponse first = redeem(token(layout(sent(id, 1).getFirst().body())));
    tg.push(tg.callback(id, null, id, "private", "logoutall"));
    assertThat(sent(id, 2).get(1).body().path("text").asString("")).startsWith("已退出所有网页会话");
    assertThat(mvc.perform(get("/api/me/session").cookie(first.getCookie("fx_session"))).andReturn().getResponse().getStatus()).isEqualTo(401);

    tg.push(tg.text(id, null, "/start open_positions"));
    List<String> menu = layout(sent(id, 3).get(2).body());
    assertFreshMenu(menu, "进入持仓 ›");
    assertThat(menu).as("持仓只出现一次（放在第一个）").noneMatch(b -> b.startsWith("持仓|"));
    MockHttpServletResponse r = redeem(token(menu, "进入持仓 ›"));
    assertThat(r.getContentAsString()).isEqualTo("{\"next\":\"/positions\"}");
    assertThat(mvc.perform(get("/api/me/session").cookie(r.getCookie("fx_session"))).andReturn().getResponse().getContentAsString())
        .contains("\"customerCode\":\"" + account.customerCode(a.userId()) + "\"");

    // 就算客户点的不是第一个，菜单里别的按钮（例如「行情」）也一样能登录——不会再回到「回到机器人继续」
    tg.push(tg.text(id, null, "/start open_positions"));
    assertThat(redeem(token(layout(sent(id, 4).get(3).body()), "行情")).getContentAsString()).isEqualTo("{\"next\":\"/markets\"}");
  }

  @Test
  void start参数里的页面只认白名单_不认识的退回默认菜单_reauth也能带页面() throws Exception {
    long id = newId();
    accounts.openAccount(id, null);
    tg.push(tg.text(id, null, "/start open_admin"));
    assertFreshMenu(layout(sent(id, 1).getFirst().body()), UpdateHandler.TEXT_ENTER);
    tg.push(tg.text(id, null, "/start open_withdraw"));
    List<String> w = layout(sent(id, 2).get(1).body());
    assertFreshMenu(w, "进入提现 ›");
    assertThat(redeem(token(w, "进入提现 ›")).getContentAsString()).isEqualTo("{\"next\":\"/assets/withdraw\"}");
    tg.push(tg.text(id, null, "/start reauth_markets"));
    assertFreshMenu(layout(sent(id, 3).get(2).body()), "进入行情 ›");
  }

  @Autowired java.time.Clock clock;
  @Autowired app.trading.account.auth.AuthAccess authAccess;

  int activeSessions(long userId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM account_session WHERE user_id = ? AND revoked_at IS NULL", Integer.class, userId);
  }

  @Test
  void 同组两个令牌同时用_只有一个换到会话_另一个回过期_不是500() throws Exception {
    long id = newId();
    TgAccount a = accounts.openAccount(id, null);
    for (int round = 1; round <= 5; round++) {
      tg.push(tg.text(id, null, "/start open"));
      List<String> menu = layout(sent(id, round).get(round - 1).body());
      String[] tokens = {token(menu, "行情"), token(menu, "持仓")};
      int before = activeSessions(a.userId());
      java.util.concurrent.CyclicBarrier go = new java.util.concurrent.CyclicBarrier(2);
      java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
      try {
        List<java.util.concurrent.Future<MockHttpServletResponse>> fs = new ArrayList<>();
        for (String t : tokens) fs.add(pool.submit(() -> {
          go.await();
          return redeem(t);
        }));
        List<Integer> status = new ArrayList<>();
        for (var f : fs) {
          MockHttpServletResponse r = f.get(30, java.util.concurrent.TimeUnit.SECONDS);
          status.add(r.getStatus());
          if (r.getStatus() != 200) assertThat(r.getContentAsString()).as("第 " + round + " 轮").contains("TG_LOGIN_EXPIRED");
        }
        assertThat(status).as("第 " + round + " 轮").containsExactlyInAnyOrder(200, 400);
      } finally {
        pool.shutdownNow();
      }
      assertThat(activeSessions(a.userId())).as("第 " + round + " 轮只多一个会话").isEqualTo(before + 1);
    }
  }

  @Test
  void 浏览器里已有同一客户的机器人会话_换令牌沿用它不新建_令牌和同组照样作废() throws Exception {
    long id = newId();
    TgAccount a = accounts.openAccount(id, null);
    tg.push(tg.text(id, null, "/start"));
    MockHttpServletResponse first = redeem(token(layout(sent(id, 1).getFirst().body())));
    jakarta.servlet.http.Cookie c = first.getCookie("fx_session");
    assertThat(activeSessions(a.userId())).isEqualTo(1);

    tg.push(tg.text(id, null, "/start open_positions"));
    List<String> menu = layout(sent(id, 2).get(1).body());
    MockHttpServletResponse r = mvc.perform(post("/api/tg/link").cookie(c).contentType(MediaType.APPLICATION_JSON)
        .content("{\"token\":\"" + token(menu, "进入持仓 ›") + "\"}")).andReturn().getResponse();
    assertThat(r.getContentAsString()).isEqualTo("{\"next\":\"/positions\"}");
    assertThat(r.getCookie("fx_session").getValue()).as("沿用原来的会话").isEqualTo(c.getValue());
    assertThat(r.getHeader("Set-Cookie")).contains("Max-Age=604800");
    assertThat(activeSessions(a.userId())).as("不新建会话").isEqualTo(1);
    assertThat(redeem(token(menu, "行情")).getContentAsString()).as("同组照样作废").contains("TG_LOGIN_EXPIRED");

    // 别的客户的会话 Cookie：不沿用，照常给令牌的主人建新会话
    long other = newId();
    TgAccount b = accounts.openAccount(other, null);
    tg.push(tg.text(other, null, "/start"));
    MockHttpServletResponse rb = mvc.perform(post("/api/tg/link").cookie(c).contentType(MediaType.APPLICATION_JSON)
        .content("{\"token\":\"" + token(layout(sent(other, 1).getFirst().body())) + "\"}")).andReturn().getResponse();
    assertThat(rb.getCookie("fx_session").getValue()).isNotEqualTo(c.getValue());
    assertThat(mvc.perform(get("/api/me/session").cookie(rb.getCookie("fx_session"))).andReturn().getResponse().getContentAsString())
        .contains("\"customerCode\":\"" + account.customerCode(b.userId()) + "\"");
  }

  @Test
  void 要重新授权时_start_reauth_positions_授权后的新菜单把持仓放第一个() throws Exception {
    long id = newId();
    TgAccount a = accounts.openAccount(id, null);
    ((app.trading.support.MutableClock) clock).advance(Duration.ofSeconds(1));
    authAccess.securityEvent(a.userId(), app.trading.account.api.SecurityEvent.PIN_SET);
    tg.push(tg.text(id, null, "/start reauth_positions"));
    FakeTelegram.Call prompt = null;
    long end = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (prompt == null && System.nanoTime() < end) {
      for (FakeTelegram.Call c : sent(id, 0)) if (c.body().path("text").asString("").contains("安全变更") && layout(c.body()).contains("重新授权|" + UpdateHandler.CB_REAUTH + ":positions")) prompt = c;
      Thread.sleep(20);
    }
    assertThat(prompt).as("要重新授权的提示，按钮带上持仓页").isNotNull();
    assertThat(layout(prompt.body())).containsExactly("重新授权|" + UpdateHandler.CB_REAUTH + ":positions");
    ((app.trading.support.MutableClock) clock).advance(Duration.ofSeconds(1));
    int n = sent(id, 0).size();
    tg.push(tg.callback(id, null, id, "private", UpdateHandler.CB_REAUTH + ":positions"));
    FakeTelegram.Call menu = null;
    end = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (menu == null && System.nanoTime() < end) {
      for (FakeTelegram.Call c : sent(id, 0).subList(n, sent(id, 0).size())) if (c.body().path("text").asString("").startsWith("客户号 ")) menu = c;
      Thread.sleep(20);
    }
    assertThat(menu).as("授权后的新菜单").isNotNull();
    assertFreshMenu(layout(menu.body()), "进入持仓 ›");
    assertThat(redeem(token(layout(menu.body()), "进入持仓 ›")).getContentAsString()).isEqualTo("{\"next\":\"/positions\"}");
  }

  @Test
  void 旧消息上的回调按钮_转发来的也只给点的人发他自己的新菜单_没开户的拿不到令牌() throws Exception {
    long owner = newId();
    accounts.openAccount(owner, null);
    long clicker = newId();
    TgAccount c = accounts.openAccount(clicker, null);
    long stranger = newId();
    int tokensBefore = jdbc.queryForObject("SELECT COUNT(*) FROM account_tg_link_token", Integer.class);

    // owner 的旧消息被转发到 clicker 那边，clicker 点了以前的回调按钮「持仓」（回调里 from 是 clicker、聊天是 owner）
    tg.push(tg.callback(clicker, null, owner, "private", "open:/positions"));
    FakeTelegram.Call reply = sent(clicker, 1).getFirst();
    assertThat(reply.body().path("text").asString("")).isEqualTo("客户号 " + account.customerCode(c.userId()) + "。");
    List<String> menu = layout(reply.body());
    assertFreshMenu(menu, "进入持仓 ›");
    String t = token(menu, "进入持仓 ›");
    assertThat(mvc.perform(get("/api/me/session").cookie(redeem(t).getCookie("fx_session"))).andReturn().getResponse().getContentAsString())
        .as("令牌是点的人自己的").contains("\"customerCode\":\"" + account.customerCode(c.userId()) + "\"");
    Thread.sleep(300);
    assertThat(tg.calls().stream().filter(x -> x.body().path("chat_id").asString("").equals(String.valueOf(owner)))).as("不给原主发、不改原主的消息").isEmpty();

    tg.push(tg.callback(stranger, null, owner, "private", "open:/positions"));
    assertThat(sent(stranger, 1).getFirst().body().path("text").asString("")).as("没开户：只提示开户").containsAnyOf("暂未开放开户", "请先发 /start 授权开户");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_tg_link_token", Integer.class)).as("只做了 clicker 那一组（五页各一个）令牌").isEqualTo(tokensBefore + 5);
  }

  @Test
  void 退出所有网页会话_作废全部网页会话() throws Exception {
    long id = newId();
    TgAccount a = accounts.openAccount(id, null);
    tg.push(tg.text(id, null, "/start open"));
    MockHttpServletResponse r = redeem(token(layout(sent(id, 1).getFirst().body())));
    assertThat(mvc.perform(get("/api/me/session").cookie(r.getCookie("fx_session"))).andReturn().getResponse().getStatus()).isEqualTo(200);
    tg.push(tg.callback(id, null, id, "private", "logoutall"));
    assertThat(sent(id, 2).get(1).body().path("text").asString("")).startsWith("已退出所有网页会话");
    assertThat(mvc.perform(get("/api/me/session").cookie(r.getCookie("fx_session"))).andReturn().getResponse().getStatus()).isEqualTo(401);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_session WHERE user_id = ? AND revoked_at IS NULL", Integer.class, a.userId())).isZero();
  }

  MockHttpServletResponse redeemWith(String token, String ua, jakarta.servlet.http.Cookie... cookies) throws Exception {
    var b = post("/api/tg/link").contentType(MediaType.APPLICATION_JSON).content("{\"token\":\"" + token + "\"}").header("User-Agent", ua)
        .with(r -> {
          r.setRemoteAddr("203.0.113.9");
          return r;
        });
    if (cookies.length > 0) b = b.cookie(cookies);
    return mvc.perform(b).andReturn().getResponse();
  }

  int newDeviceNotices(long userId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM notify_record WHERE user_id = ? AND template_code = 'LOGIN_NEW_DEVICE'", Integer.class, userId);
  }

  /** 发一套新菜单，取「进入交易 ›」的令牌 */
  String freshToken(long id, int nth) throws Exception {
    tg.push(tg.text(id, null, "/start"));
    List<FakeTelegram.Call> menus = tg.await("sendMessage", c -> c.body().path("chat_id").asString("").equals(String.valueOf(id))
        && c.body().path("text").asString("").startsWith("客户号"), nth, Duration.ofSeconds(15));
    return token(layout(menus.get(nth - 1).body()));
  }

  static final String SAFARI = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_7 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.7 Mobile/15E148 Safari/604.1";
  static final String CHROME = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_7 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) CriOS/131.0 Mobile/15E148 Safari/604.1";

  /**
   * 12/01 加固 A：新设备第一次打开网页时机器人提醒一次；同一台设备（设备 Cookie）不再提醒；开户后第一次、带着自己以前会话 Cookie 的浏览器不提醒。
   * 同是 iPhone · Safari 的另一台手机（没有设备 Cookie）照样提醒——这就是不用 User-Agent 分设备的原因。
   * （每次都不带会话 Cookie 打开，所以每次都新建会话；带着有效会话 Cookie 时沿用旧会话、不算新建）
   */
  @Test
  void 新设备提醒_每台设备只提醒一次_第一次进网页和自己用过的浏览器不提醒() throws Exception {
    long id = newId();
    TgAccount a = accounts.openAccount(id, null);
    // ① 开户后第一次进网页：不提醒，发设备 Cookie
    MockHttpServletResponse first = redeemWith(freshToken(id, 1), SAFARI);
    assertThat(first.getStatus()).isEqualTo(200);
    jakarta.servlet.http.Cookie s1 = first.getCookie("fx_session");
    jakarta.servlet.http.Cookie d1 = first.getCookie("fx_device");
    assertThat(d1).isNotNull();
    assertThat(java.util.Arrays.stream(first.getHeaders("Set-Cookie").toArray(String[]::new)).filter(h -> h.startsWith("fx_device=")).findFirst().orElseThrow())
        .contains("HttpOnly").contains("SameSite=Lax").contains("Path=/api/tg").contains("Max-Age=34560000");
    assertThat(newDeviceNotices(a.userId())).isZero();
    // ② 同一台设备再进（带着设备 Cookie）：不提醒
    assertThat(redeemWith(freshToken(id, 2), SAFARI, d1).getStatus()).isEqualTo(200);
    assertThat(newDeviceNotices(a.userId())).isZero();
    // ③ 另一台 iPhone · Safari（没有设备 Cookie、没有会话 Cookie）：提醒一次
    MockHttpServletResponse other = redeemWith(freshToken(id, 3), SAFARI);
    assertThat(other.getStatus()).isEqualTo(200);
    assertThat(newDeviceNotices(a.userId())).isEqualTo(1);
    jakarta.servlet.http.Cookie d2 = other.getCookie("fx_device");
    assertThat(d2.getValue()).isNotEqualTo(d1.getValue());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_known_device WHERE user_id = ? AND device_hash = ?", Integer.class, a.userId(), d2.getValue()))
        .as("库里只存哈希").isZero();
    // ④ 这台再进：不再提醒
    assertThat(redeemWith(freshToken(id, 4), SAFARI, d2).getStatus()).isEqualTo(200);
    assertThat(newDeviceNotices(a.userId())).isEqualTo(1);
    // ⑤ 清了设备 Cookie、但还带着自己以前的会话 Cookie（已作废）的浏览器：已知设备从没清空过时算自己用过的浏览器，不提醒
    jdbc.update("UPDATE account_session SET revoked_at = UTC_TIMESTAMP(3) WHERE user_id = ?", a.userId());
    assertThat(redeemWith(freshToken(id, 5), CHROME, s1).getStatus()).isEqualTo(200);
    assertThat(newDeviceNotices(a.userId())).isEqualTo(1);
    // 提醒走通知模块（只发 Telegram，高优先级；文案、按钮「不是我，冻结提现」「退出所有网页会话」见 TelegramWorkerTest）。
    // 标题是新文案，参数里是设备大致信息和打码的 IP，没有内部编号（C162）
    assertThat(jdbc.queryForObject("SELECT title FROM notify_record WHERE user_id = ? AND template_code = 'LOGIN_NEW_DEVICE'", String.class, a.userId()))
        .isEqualTo("新设备打开了网页");
    String payload = jdbc.queryForObject("SELECT CAST(JSON_EXTRACT(payload, '$.params') AS CHAR) FROM common_task WHERE JSON_UNQUOTE(JSON_EXTRACT(payload, '$.template')) = "
        + "'LOGIN_NEW_DEVICE' AND JSON_EXTRACT(payload, '$.userId') = ? ORDER BY id DESC LIMIT 1", String.class, a.userId());
    assertThat(payload).contains("iPhone · Safari").contains("203.0.113.*");
    // 点「不是我，冻结提现」：机器人先让确认（现有的冻结流程）
    tg.push(tg.callback(id, null, id, "private", "wdfreeze"));
    assertThat(tg.await("sendMessage", c -> c.body().path("chat_id").asString("").equals(String.valueOf(id))
        && c.body().path("text").asString("").startsWith("冻结提现："), 1, Duration.ofSeconds(15))).isNotEmpty();
  }


  /**
   * 12/01 PR #75 跟进：「退出所有网页会话」、安全事件、冻结账户清空已知设备——之后以前见过的设备再进也提醒一次；
   * 清空过以后，"带着自己以前的会话 Cookie 不提醒"不再适用（攻击者以前登录过的浏览器也带着这个客户的旧会话 Cookie）
   */
  @Test
  void 退出所有网页会话和安全事件清空已知设备_之后每台设备再进都提醒一次() throws Exception {
    long id = newId();
    TgAccount a = accounts.openAccount(id, null);
    MockHttpServletResponse first = redeemWith(freshToken(id, 1), SAFARI);
    jakarta.servlet.http.Cookie s1 = first.getCookie("fx_session");
    jakarta.servlet.http.Cookie d1 = first.getCookie("fx_device");
    assertThat(redeemWith(freshToken(id, 2), SAFARI, d1).getStatus()).isEqualTo(200);
    assertThat(newDeviceNotices(a.userId())).as("见过的设备").isZero();
    // 「退出所有网页会话」（机器人按钮，和提醒里的同一个）：已知设备清空
    tg.push(tg.callback(id, null, id, "private", "logoutall"));
    tg.await("sendMessage", c -> c.body().path("chat_id").asString("").equals(String.valueOf(id)) && c.body().path("text").asString("").contains("退出"), 1,
        Duration.ofSeconds(15));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_known_device WHERE user_id = ?", Integer.class, a.userId())).isZero();
    assertThat(jdbc.queryForObject("SELECT reason FROM account_known_device_reset WHERE user_id = ?", String.class, a.userId())).isEqualTo("LOGOUT_ALL");
    // 12/01：会话的作废原因也记 LOGOUT_ALL（以前是空的）
    assertThat(jdbc.queryForList("SELECT DISTINCT revoke_reason FROM account_session WHERE user_id = ? AND revoked_at IS NOT NULL", String.class, a.userId()))
        .containsExactly("LOGOUT_ALL");
    // 以前见过的设备再进：提醒
    jakarta.servlet.http.Cookie d1b = redeemWith(freshToken(id, 3), SAFARI, d1).getCookie("fx_device");
    assertThat(newDeviceNotices(a.userId())).isEqualTo(1);
    // 只带着旧会话 Cookie（已作废）、没有设备 Cookie 的浏览器：清空过以后不再当成自己用过的浏览器，提醒
    assertThat(redeemWith(freshToken(id, 4), CHROME, s1).getStatus()).isEqualTo(200);
    assertThat(newDeviceNotices(a.userId())).isEqualTo(2);
    // 安全事件（换绑、找回完成等都走这里，见 AdminTelegramLinkTest）：已知设备清空，原因 SECURITY；重新授权后同一台设备再进也提醒
    authAccess.securityEvent(a.userId(), app.trading.account.api.SecurityEvent.PIN_CHANGE);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_known_device WHERE user_id = ?", Integer.class, a.userId())).isZero();
    assertThat(jdbc.queryForObject("SELECT reason FROM account_known_device_reset WHERE user_id = ?", String.class, a.userId())).isEqualTo("SECURITY");
    accounts.reauthorize(a.userId());
    assertThat(redeemWith(freshToken(id, 5), SAFARI, d1b).getStatus()).isEqualTo(200);
    assertThat(newDeviceNotices(a.userId())).isEqualTo(3);
    // 冻结账户（怀疑信号，PR #76 复审）：已知设备清空，原因 FREEZE；解冻后同一台设备再进也提醒
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_known_device WHERE user_id = ?", Integer.class, a.userId())).isOne();
    account.freeze(a.userId());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_known_device WHERE user_id = ?", Integer.class, a.userId())).isZero();
    assertThat(jdbc.queryForObject("SELECT reason FROM account_known_device_reset WHERE user_id = ?", String.class, a.userId())).isEqualTo("FREEZE");
    account.unfreeze(a.userId());
    accounts.reauthorize(a.userId());
    assertThat(redeemWith(freshToken(id, 6), SAFARI, d1b).getStatus()).isEqualTo(200);
    assertThat(newDeviceNotices(a.userId())).isEqualTo(4);
  }

  /** 12/01 诊断：每次新设备判断写一行日志（设备 Cookie、会话 Cookie 的有无和归属、结果），不写 Cookie 的值 */
  @Test
  void 新设备判断写日志_不写Cookie的值(org.springframework.boot.test.system.CapturedOutput out) throws Exception {
    long id = newId();
    TgAccount a = accounts.openAccount(id, null);
    MockHttpServletResponse first = redeemWith(freshToken(id, 1), SAFARI);
    jakarta.servlet.http.Cookie d1 = first.getCookie("fx_device");
    jakarta.servlet.http.Cookie s1 = first.getCookie("fx_session");
    redeemWith(freshToken(id, 2), SAFARI, d1);
    redeemWith(freshToken(id, 3), CHROME);
    String log = out.getAll();
    assertThat(log).contains("新设备判断 客户 " + a.userId() + "：设备 Cookie 无，会话 Cookie 无，不提醒：开户后第一次（iPhone · Safari）")
        .contains("新设备判断 客户 " + a.userId() + "：设备 Cookie 认出，不提醒（iPhone · Safari）")
        .contains("新设备判断 客户 " + a.userId() + "：设备 Cookie 无，会话 Cookie 无，提醒（iPhone · Safari）")
        .doesNotContain(d1.getValue()).doesNotContain(s1.getValue());
  }

  /**
   * 12/01 Amos "A+B"：新设备提醒静默发送（sendMessage 的 disable_notification）；记下消息编号，下次发主菜单前删掉（deleteMessage）；
   * 连着两条提醒时第二条发出就删第一条；删不掉（超过 48 小时、已删除，Telegram 回 400）不管，主菜单照发。
   * 主菜单里「冻结提现」「当前网页会话」「退出所有网页会话」都在（assertFreshMenu 里检查）
   */
  @Test
  void 新设备提醒静默发送_下次发主菜单前删掉_删不掉也不影响() throws Exception {
    long id = newId();
    TgAccount a = accounts.openAccount(id, null);
    java.util.function.Predicate<FakeTelegram.Call> mine = c -> c.body().path("chat_id").asString("").equals(String.valueOf(id));
    var noticeOf = (java.util.function.Function<String, FakeTelegram.Call>) t -> {
      try {
        return tg.await("sendMessage", c -> mine.test(c) && c.body().path("text").asString("").equals(t), 1, Duration.ofSeconds(15)).getFirst();
      } catch (InterruptedException e) {
        throw new IllegalStateException(e);
      }
    };
    sender.send(a.userId(), "新设备打开了网页 1", app.trading.notification.api.TelegramSender.Priority.HIGH, null,
        List.of(new app.trading.notification.api.TelegramSender.Action("不是我，冻结提现", "wdfreeze")), app.trading.notification.api.TelegramSender.Delivery.DEVICE_NOTICE, null);
    FakeTelegram.Call n1 = noticeOf.apply("新设备打开了网页 1");
    assertThat(n1.body().path("disable_notification").asBoolean(false)).as("静默").isTrue();
    // 普通提醒不静默
    sender.send(a.userId(), "成交提醒", app.trading.notification.api.TelegramSender.Priority.NORMAL, null, null);
    assertThat(noticeOf.apply("成交提醒").body().has("disable_notification")).isFalse();
    // 等记下消息编号
    long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (jdbc.queryForObject("SELECT device_notice_msg_id FROM account_telegram WHERE user_id = ?", Long.class, a.userId()) == null && System.nanoTime() < end) Thread.sleep(20);
    Long m1 = jdbc.queryForObject("SELECT device_notice_msg_id FROM account_telegram WHERE user_id = ?", Long.class, a.userId());
    assertThat(m1).isNotNull();
    // 第二条提醒：发出后删掉第一条
    sender.send(a.userId(), "新设备打开了网页 2", app.trading.notification.api.TelegramSender.Priority.HIGH, null, List.of(),
        app.trading.notification.api.TelegramSender.Delivery.DEVICE_NOTICE, null);
    noticeOf.apply("新设备打开了网页 2");
    assertThat(tg.await("deleteMessage", c -> mine.test(c) && c.body().path("message_id").asLong() == m1, 1, Duration.ofSeconds(15))).hasSize(1);
    end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (m1.equals(jdbc.queryForObject("SELECT device_notice_msg_id FROM account_telegram WHERE user_id = ?", Long.class, a.userId())) && System.nanoTime() < end) Thread.sleep(20);
    Long m2 = jdbc.queryForObject("SELECT device_notice_msg_id FROM account_telegram WHERE user_id = ?", Long.class, a.userId());
    assertThat(m2).isNotNull().isNotEqualTo(m1);
    // 发主菜单：先删第二条提醒（Telegram 回 400 删不掉——超过 48 小时或已删除——也不管），主菜单照发，冻结和退出入口都在
    tg.failNext("deleteMessage", 400, 1);
    tg.push(tg.text(id, null, "/start"));
    assertThat(tg.await("deleteMessage", c -> mine.test(c) && c.body().path("message_id").asLong() == m2, 1, Duration.ofSeconds(15))).hasSize(1);
    FakeTelegram.Call menu = tg.await("sendMessage", c -> mine.test(c) && c.body().path("text").asString("").startsWith("客户号"), 1, Duration.ofSeconds(15)).getFirst();
    assertFreshMenu(layout(menu.body()), UpdateHandler.TEXT_ENTER);
    assertThat(jdbc.queryForObject("SELECT device_notice_msg_id FROM account_telegram WHERE user_id = ?", Long.class, a.userId())).as("取出后清空").isNull();
    // 再发主菜单：没有要删的
    tg.push(tg.text(id, null, "/start"));
    tg.await("sendMessage", c -> mine.test(c) && c.body().path("text").asString("").startsWith("客户号"), 2, Duration.ofSeconds(15));
    assertThat(tg.calls("deleteMessage").stream().filter(mine).count()).isEqualTo(2);
  }
}
