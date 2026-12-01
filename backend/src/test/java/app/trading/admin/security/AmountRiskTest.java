package app.trading.admin.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import app.trading.market.config.SymbolCatalog;
import app.trading.market.quote.QuoteProcessor;
import app.trading.market.quote.RawQuote;
import app.trading.support.FixedClockConfig;
import app.trading.trading.api.Bucket;
import app.trading.trading.api.LedgerApi;
import app.trading.trading.api.LedgerCommand;
import app.trading.trading.api.LedgerEntryType;
import jakarta.servlet.http.Cookie;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 12/01 按金额的后台风控（迁移 V54）：穿仓金额记录和汇总、按金额自动暂停（默认关）、对敲配对（风控页、提现审核页）、默认下单方式的后台设置。
 * 价格：XAUUSD 原始 4126.35 / 4126.75，客户价 4126.25 / 4126.85（点差各 0.1）；合约 100。
 * 时钟固定在 2026-10-14，持仓的开仓、平仓时间是数据库时间（更晚），所以"当日""近 7 天"都包含本测试的数据；别的测试也会写数据，断言都按本测试的客户或差值。
 */
class AmountRiskTest extends AdminTestSupport {

  @Autowired LedgerApi ledger;
  @Autowired QuoteProcessor processor;
  @Autowired SymbolCatalog catalog;
  final ObjectMapper json = new ObjectMapper();

  record Customer(long id, String name, Cookie cookie) {}

  JsonNode body(MockHttpServletResponse r) throws Exception {
    assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
    return json.readTree(r.getContentAsString());
  }

  @BeforeEach
  void setUp() {
    jdbc.update("UPDATE market_symbol SET min_lots = 0.001, lot_step = 0.001 WHERE code = 'XAUUSD'");
    catalog.reload();
    processor.process(new RawQuote("XAUUSD", new BigDecimal("4126.35"), new BigDecimal("4126.75"), FixedClockConfig.NOW));
  }

  @AfterEach
  void tearDown() {
    jdbc.update("UPDATE risk_switch SET auto_liquidation = 1 WHERE id = 1");
    jdbc.update("UPDATE common_config SET value = 'false' WHERE config_key = 'risk.amountAutoPause'");
    jdbc.update("UPDATE common_config SET value = '5000' WHERE config_key = 'risk.amountPauseShortfallUsd'");
    jdbc.update("UPDATE common_config SET value = '1000' WHERE config_key = 'risk.shortfallAlertUsd'");
    jdbc.update("UPDATE common_config SET value = '10' WHERE config_key = 'risk.pairWindowMinutes'");
    config.refresh();
    jdbc.update("UPDATE common_config SET value = 'LOTS' WHERE config_key = 'trading.defaultOrderMode'");
    jdbc.update("UPDATE market_symbol SET default_order_mode = 'AMOUNT' WHERE code = 'XAUUSD'");
    jdbc.update("UPDATE market_symbol SET default_order_mode = NULL WHERE code = 'EURUSD'");
    catalog.reload();
    processor.process(new RawQuote("XAUUSD", new BigDecimal("4126.35"), new BigDecimal("4126.75"), FixedClockConfig.NOW));
  }

  Customer customer(String balance) throws Exception {
    String name = unique("Amt");
    String email = unique("a") + "@example.com";
    jdbc.update("INSERT INTO account_user (email, status) VALUES (?, 'ACTIVE')", email);
    long id = jdbc.queryForObject("SELECT id FROM account_user WHERE email = ?", Long.class, email);
    jdbc.update("INSERT INTO account_profile (user_id, first_name, middle_name, last_name, birth_date, nationality) VALUES (?, ?, '', 'T', '1990-01-02', 'SG')",
        id, name);
    ledger.openAccount(id);
    ledger.apply(new LedgerCommand(id, Bucket.BALANCE, new BigDecimal(balance), LedgerEntryType.DEPOSIT, "TEST", "dep-" + id, "测试入金"));
    String token = UUID.randomUUID().toString();
    String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
    jdbc.update("INSERT INTO account_session (user_id, token_hash, created_at, last_seen_at, expires_at) VALUES (?, ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3), "
        + "UTC_TIMESTAMP(3) + INTERVAL 1 DAY)", id, hash);
    return new Customer(id, name, new Cookie("fx_session", token));
  }

  /** 按金额市价单：本金 100、0.242 手（约 ×999）；返回接口的响应 */
  MockHttpServletResponse amount(Customer c, String side, String ip) throws Exception {
    String body = "{\"symbol\":\"XAUUSD\",\"type\":\"market\",\"side\":\"" + side + "\",\"lots\":\"0.242\",\"mode\":\"amount\",\"margin\":\"100\",\"clientOrderId\":\""
        + UUID.randomUUID() + "\"}";
    return call(post("/api/trading/orders"), c.cookie(), body, ip);
  }

  MockHttpServletResponse lots(Customer c, String side) throws Exception {
    String body = "{\"symbol\":\"XAUUSD\",\"type\":\"market\",\"side\":\"" + side + "\",\"lots\":\"0.01\",\"leverage\":100,\"clientOrderId\":\"" + UUID.randomUUID() + "\"}";
    return call(post("/api/trading/orders"), c.cookie(), body);
  }

  String positionNo(Customer c) {
    return String.valueOf(jdbc.queryForObject("SELECT public_no FROM trading_position WHERE user_id = ? AND status = 'OPEN' ORDER BY id DESC LIMIT 1", Long.class,
        c.id()));
  }

  BigDecimal shortfallToday(JsonNode risk) {
    return new BigDecimal(risk.get("shortfall").get("today").asString());
  }

  @Test
  void 跳空强平_亏损封顶本金_穿仓金额记在持仓上_风控页当日按品种按客户汇总_客户接口看不到() throws Exception {
    Admin a = withRoles(role(Permission.RISK_VIEW, Permission.POSITION_VIEW, Permission.POSITION_LIQUIDATE));
    Customer c = customer("1000");
    BigDecimal before = shortfallToday(body(call(get("/api/admin/risk/amount"), a.cookie(), null)));
    assertThat(amount(c, "buy", "100.99.7.20").getStatus()).isEqualTo(200);
    String no = positionNo(c);
    // 关掉自动强平，免得报价一跳就被撮合先平掉（结果一样，只是这里要确定由谁平）
    jdbc.update("UPDATE risk_switch SET auto_liquidation = 0 WHERE id = 1");
    // 跳空：客户卖出价 4100.00，比强平价 4122.72 低。亏损 (4100.00 − 4126.85) × 0.242 × 100 = −649.77，封顶 −100，穿仓 549.77
    processor.process(new RawQuote("XAUUSD", new BigDecimal("4100.10"), new BigDecimal("4100.50"), FixedClockConfig.NOW.plusSeconds(1)));
    body(call(post("/api/admin/positions/" + no + "/liquidate"), a.cookie(), "{\"reason\":\"跳空\"}"));

    var row = jdbc.queryForMap("SELECT realized_pnl, shortfall, close_reason FROM trading_position WHERE public_no = ?", Long.parseLong(no));
    assertThat((BigDecimal) row.get("realized_pnl")).isEqualByComparingTo("-100");
    assertThat((BigDecimal) row.get("shortfall")).isEqualByComparingTo("549.77");
    assertThat(row.get("close_reason")).isEqualTo("LIQUIDATED");
    assertThat(jdbc.queryForObject("SELECT remark FROM trading_ledger l JOIN trading_account t ON t.id = l.account_id WHERE t.user_id = ? AND l.entry_type = 'REALIZED_PNL'",
        String.class, c.id())).isEqualTo("平仓盈亏 XAUUSD LIQUIDATED 穿仓 549.77");
    // 余额只少本金 100 和手续费（不会因为穿仓变负）
    assertThat(jdbc.queryForObject("SELECT balance FROM trading_account WHERE user_id = ?", BigDecimal.class, c.id()).compareTo(new BigDecimal("890"))).isPositive();

    JsonNode risk = body(call(get("/api/admin/risk/amount"), a.cookie(), null));
    assertThat(shortfallToday(risk).subtract(before)).isEqualByComparingTo("549.77");
    assertThat(risk.get("shortfall").get("days").asInt()).isEqualTo(7);
    assertThat(risk.get("shortfall").get("bySymbol").toString()).contains("\"key\":\"XAUUSD\"");
    JsonNode mine = null;
    for (JsonNode g : risk.get("shortfall").get("byCustomer")) if (g.get("key").asString().equals(String.valueOf(c.id()))) mine = g;
    assertThat(mine).as("按客户里有这个客户").isNotNull();
    assertThat(mine.get("amount").asString()).isEqualTo("549.77");
    assertThat(mine.get("count").asLong()).isEqualTo(1);
    assertThat(mine.get("name").asString()).startsWith(c.name());
    assertThat(risk.get("shortfall").get("byDay").get(0).get("amount").asString()).isNotBlank();
    // 后台已平仓列表带穿仓金额
    JsonNode closed = body(call(get("/api/admin/positions/closed?keyword=" + no), a.cookie(), null));
    assertThat(closed.get("items").get(0).get("shortfall").asString()).isEqualTo("549.77");
    assertThat(closed.get("items").get(0).get("orderMode").asString()).isEqualTo("amount");

    // 客户自己的接口：历史、资金流水、订单里都没有穿仓和 IP
    for (String path : List.of("/api/trading/history", "/api/trading/ledger", "/api/trading/orders")) {
      String text = call(get(path), c.cookie(), null).getContentAsString();
      assertThat(text).as(path).doesNotContain("shortfall").doesNotContain("穿仓").doesNotContain("549.77").doesNotContain("100.99.7.").doesNotContain("clientIp");
    }
  }

  @Test
  void 自动暂停_默认关_打开后品种当日穿仓达到阈值只拒按金额开仓_按手数照常_客户看到品种暂停开仓() throws Exception {
    Admin r = withRoles(role(Permission.RISK_VIEW, Permission.RISK_THRESHOLD, Permission.POSITION_LIQUIDATE));
    Customer c = customer("5000");
    JsonNode s0 = body(call(get("/api/admin/risk/amount"), r.cookie(), null)).get("settings");
    assertThat(s0.get("autoPause").asBoolean()).as("默认关").isFalse();
    assertThat(s0.get("shortfallAlertUsd").asString()).isEqualTo("1000");
    assertThat(s0.get("pauseShortfallUsd").asString()).isEqualTo("5000");
    assertThat(s0.get("pairWindowMinutes").asInt()).isEqualTo(10);

    // 造一笔穿仓
    assertThat(amount(c, "buy", "100.99.7.21").getStatus()).isEqualTo(200);
    jdbc.update("UPDATE risk_switch SET auto_liquidation = 0 WHERE id = 1");
    processor.process(new RawQuote("XAUUSD", new BigDecimal("4100.10"), new BigDecimal("4100.50"), FixedClockConfig.NOW.plusSeconds(1)));
    body(call(post("/api/admin/positions/" + positionNo(c) + "/liquidate"), r.cookie(), "{\"reason\":\"跳空\"}"));
    processor.process(new RawQuote("XAUUSD", new BigDecimal("4126.35"), new BigDecimal("4126.75"), FixedClockConfig.NOW.plusSeconds(2)));

    // 开关关着：阈值再低也不暂停
    body(call(put("/api/admin/risk/amount-settings"), r.cookie(), "{\"pauseShortfallUsd\":\"0.01\",\"reason\":\"演练\"}"));
    assertThat(amount(c, "buy", "100.99.7.21").getStatus()).isEqualTo(200);

    // 打开：按金额被拒（和"品种暂停开仓"同一个错误码），按手数照常
    JsonNode on = body(call(put("/api/admin/risk/amount-settings"), r.cookie(), "{\"autoPause\":true,\"reason\":\"演练\"}"));
    assertThat(on.get("settings").get("autoPause").asBoolean()).isTrue();
    MockHttpServletResponse rejected = amount(c, "sell", "100.99.7.21");
    assertThat(rejected.getStatus()).isNotEqualTo(200);
    assertThat(rejected.getContentAsString()).contains("SYMBOL_PAUSED").doesNotContain("穿仓").doesNotContain("shortfall");
    assertThat(lots(c, "buy").getStatus()).as("按手数不受影响").isEqualTo(200);

    // 阈值 0 = 不暂停
    body(call(put("/api/admin/risk/amount-settings"), r.cookie(), "{\"pauseShortfallUsd\":\"0\",\"reason\":\"演练\"}"));
    assertThat(amount(c, "sell", "100.99.7.21").getStatus()).isEqualTo(200);
    assertThat(audits("risk.amount_settings").stream().filter(x -> x.contains(" " + r.username() + " ")).toList()).hasSize(3)
        .allSatisfy(x -> assertThat(x).startsWith("SUCCESS"));
  }

  @Test
  void 设置_要原因_格式不对拒绝_只有风控阈值权限能改_看板要风控查看权限() throws Exception {
    Admin view = withRoles(role(Permission.RISK_VIEW));
    Admin edit = withRoles(role(Permission.RISK_VIEW, Permission.RISK_THRESHOLD));
    Admin none = withRoles(role(Permission.ORDER_VIEW));
    assertThat(call(get("/api/admin/risk/amount"), none.cookie(), null).getStatus()).isEqualTo(403);
    assertThat(call(put("/api/admin/risk/amount-settings"), view.cookie(), "{\"autoPause\":true,\"reason\":\"x\"}").getStatus()).isEqualTo(403);
    assertThat(call(put("/api/admin/risk/amount-settings"), edit.cookie(), "{\"autoPause\":true}").getStatus()).isEqualTo(400);
    for (String bad : List.of("{\"shortfallAlertUsd\":\"-1\",\"reason\":\"x\"}", "{\"shortfallAlertUsd\":\"1.234\",\"reason\":\"x\"}",
        "{\"pauseShortfallUsd\":\"abc\",\"reason\":\"x\"}", "{\"pairWindowMinutes\":0,\"reason\":\"x\"}", "{\"pairWindowMinutes\":61,\"reason\":\"x\"}")) {
      MockHttpServletResponse res = call(put("/api/admin/risk/amount-settings"), edit.cookie(), bad);
      assertThat(res.getStatus()).as(bad).isEqualTo(400);
    }
    JsonNode ok = body(call(put("/api/admin/risk/amount-settings"), edit.cookie(), "{\"shortfallAlertUsd\":\"2500.5\",\"pairWindowMinutes\":30,\"reason\":\"调整\"}"));
    assertThat(ok.get("settings").get("shortfallAlertUsd").asString()).isEqualTo("2500.5");
    assertThat(ok.get("settings").get("pairWindowMinutes").asInt()).isEqualTo(30);
    assertThat(ok.get("settings").get("autoPause").asBoolean()).as("没传的不改").isFalse();
    body(call(put("/api/admin/risk/amount-settings"), edit.cookie(), "{\"shortfallAlertUsd\":\"1000\",\"pairWindowMinutes\":10,\"reason\":\"改回\"}"));
    // 客户会话调后台接口：没有后台登录
    Customer c = customer("10");
    assertThat(call(get("/api/admin/risk/amount"), null, null).getStatus()).isEqualTo(401);
    assertThat(call(put("/api/admin/risk/amount-settings"), c.cookie(), "{\"autoPause\":true,\"reason\":\"x\"}").getStatus()).isEqualTo(401);
  }

  @Test
  void 对敲配对_同IP段_同设备_同KYC证件_同品种反向_时间窗口内_风控页和提现审核页都标出_没关联的不算() throws Exception {
    Admin a = withRoles(role(Permission.RISK_VIEW, Permission.WITHDRAWAL_VIEW));
    Customer ipA = customer("1000");
    Customer ipB = customer("1000");
    Customer devC = customer("1000");
    Customer devD = customer("1000");
    Customer kycE = customer("1000");
    Customer kycF = customer("1000");
    Customer lone = customer("1000");
    // 设备：C、D 用过同一台；KYC：E、F 已通过的证件相同（号码写法不同：空格、大小写）。IP 段、设备每次随机，重复跑不会和上次的数据配上
    LocalDateTime now = LocalDateTime.now();
    String dev = hex64();
    int x = 1 + (int) (System.nanoTime() % 200 + 200) % 200;
    int y = 1 + (int) (System.nanoTime() / 7 % 250 + 250) % 250;
    jdbc.update("INSERT INTO account_known_device (user_id, device_hash, label, first_seen_at, last_seen_at) VALUES (?, ?, 'x', ?, ?), (?, ?, 'x', ?, ?)",
        devC.id(), dev, now, now, devD.id(), dev, now, now);
    jdbc.update("INSERT INTO account_known_device (user_id, device_hash, label, first_seen_at, last_seen_at) VALUES (?, ?, 'x', ?, ?)", lone.id(), hex64(),
        now, now);
    String doc = "G" + System.nanoTime();
    jdbc.update("INSERT INTO account_kyc_application (user_id, doc_type, doc_number, front_key, back_key, selfie_key, status) VALUES (?, 'PASSPORT', ?, 'f', 'b', 's', "
        + "'APPROVED'), (?, 'PASSPORT', ?, 'f', 'b', 's', 'APPROVED')", kycE.id(), doc, kycF.id(), " " + doc.toLowerCase() + " ");

    assertThat(amount(ipA, "buy", "11." + x + "." + y + ".7").getStatus()).isEqualTo(200);
    assertThat(amount(ipB, "sell", "11." + x + "." + y + ".99").getStatus()).isEqualTo(200);
    assertThat(amount(devC, "buy", "11." + x + "." + (y + 1) + ".1").getStatus()).isEqualTo(200);
    assertThat(amount(devD, "sell", "11." + x + "." + (y + 2) + ".1").getStatus()).isEqualTo(200);
    assertThat(amount(kycE, "buy", "2001:db8:" + Integer.toHexString(x) + ":" + Integer.toHexString(y) + "::5").getStatus()).isEqualTo(200);
    assertThat(amount(kycF, "sell", "2001:db8:" + Integer.toHexString(x) + ":" + Integer.toHexString(y + 1) + "::5").getStatus()).isEqualTo(200);
    // 没有任何关联：IP 段、设备、KYC 都不同
    assertThat(amount(lone, "sell", "11." + x + "." + (y + 3) + ".9").getStatus()).isEqualTo(200);
    assertThat(jdbc.queryForObject("SELECT client_ip FROM trading_order WHERE user_id = ?", String.class, ipA.id())).isEqualTo("11." + x + "." + y + ".7");

    JsonNode risk = body(call(get("/api/admin/risk/amount"), a.cookie(), null));
    assertThat(risk.get("pairDays").asInt()).isEqualTo(7);
    List<String> mine = new ArrayList<>();
    for (JsonNode p : risk.get("pairs")) {
      long u = p.get("a").get("customerId").asLong();
      long v = p.get("b").get("customerId").asLong();
      List<Long> ours = List.of(ipA.id(), ipB.id(), devC.id(), devD.id(), kycE.id(), kycF.id(), lone.id());
      if (!ours.contains(u) && !ours.contains(v)) continue;
      assertThat(p.get("symbol").asString()).isEqualTo("XAUUSD");
      assertThat(p.get("a").get("side").asString()).isNotEqualTo(p.get("b").get("side").asString());
      mine.add(Math.min(u, v) + "-" + Math.max(u, v) + " " + p.get("links").toString() + " " + (p.get("ipPrefix").isNull() ? "-" : p.get("ipPrefix").asString()));
    }
    assertThat(mine).containsExactlyInAnyOrder(
        Math.min(ipA.id(), ipB.id()) + "-" + Math.max(ipA.id(), ipB.id()) + " [\"ip\"] 11." + x + "." + y + ".*",
        Math.min(devC.id(), devD.id()) + "-" + Math.max(devC.id(), devD.id()) + " [\"device\"] -",
        Math.min(kycE.id(), kycF.id()) + "-" + Math.max(kycE.id(), kycF.id()) + " [\"kyc\"] -");

    // 提现审核页：A 有一笔待审核提现，详情里列出和 B 的配对；没有关联的客户为空列表
    long wa = withdrawal(ipA.id());
    JsonNode detail = body(call(get("/api/admin/withdrawals/" + wa), a.cookie(), null));
    assertThat(detail.get("amountPairs")).hasSize(1);
    assertThat(detail.get("amountPairs").get(0).get("links").toString()).isEqualTo("[\"ip\"]");
    long wl = withdrawal(lone.id());
    assertThat(body(call(get("/api/admin/withdrawals/" + wl), a.cookie(), null)).get("amountPairs")).isEmpty();
    // 只有提现查看权限：看不到配对明细（别的客户的名字、IP 段），只有"有没有"
    Admin wdOnly = withRoles(role(Permission.WITHDRAWAL_VIEW));
    JsonNode limited = body(call(get("/api/admin/withdrawals/" + wa), wdOnly.cookie(), null));
    assertThat(limited.get("amountPairs").isNull()).isTrue();
    assertThat(limited.get("amountPairFlag").asBoolean()).isTrue();
    assertThat(limited.toString()).doesNotContain(ipB.name()).doesNotContain("11." + x + "." + y);
    assertThat(body(call(get("/api/admin/withdrawals/" + wl), wdOnly.cookie(), null)).get("amountPairFlag").asBoolean()).isFalse();
  }

  @Test
  void 对敲配对_时间窗口在库里筛_相隔11分钟不算_9分钟算() throws Exception {
    Admin a = withRoles(role(Permission.RISK_VIEW));
    Customer g = customer("1000");
    Customer h = customer("1000");
    String doc = "W" + System.nanoTime();
    jdbc.update("INSERT INTO account_kyc_application (user_id, doc_type, doc_number, front_key, back_key, selfie_key, status) VALUES (?, 'ID_CARD', ?, 'f', 'b', 's', "
        + "'APPROVED'), (?, 'ID_CARD', ?, 'f', 'b', 's', 'APPROVED')", g.id(), doc, h.id(), doc);
    assertThat(amount(g, "buy", "100.99.7.200").getStatus()).isEqualTo(200);
    assertThat(amount(h, "sell", "100.99.7.201").getStatus()).isEqualTo(200);
    jdbc.update("UPDATE trading_position SET opened_at = opened_at - INTERVAL 11 MINUTE WHERE user_id = ?", g.id());
    assertThat(pairsOf(a, g, h)).as("窗口 10 分钟，相隔 11 分钟").isEmpty();
    jdbc.update("UPDATE trading_position SET opened_at = opened_at + INTERVAL 2 MINUTE WHERE user_id = ?", g.id());
    assertThat(pairsOf(a, g, h)).hasSize(1).first().satisfies(p -> {
      assertThat(p.get("links").toString()).as("运营商级 NAT 地址不算 IP 关联").isEqualTo("[\"kyc\"]");
      assertThat(p.get("secondsApart").asLong()).isBetween(530L, 560L);
    });
  }

  List<JsonNode> pairsOf(Admin a, Customer x, Customer y) throws Exception {
    List<JsonNode> out = new ArrayList<>();
    for (JsonNode p : body(call(get("/api/admin/risk/amount"), a.cookie(), null)).get("pairs")) {
      long u = p.get("a").get("customerId").asLong();
      long v = p.get("b").get("customerId").asLong();
      if ((u == x.id() && v == y.id()) || (u == y.id() && v == x.id())) out.add(p);
    }
    return out;
  }

  @Test
  void 攻击_客户自己带XForwardedFor或在请求体里带clientIp_记的是真实来源IP() throws Exception {
    Customer c = customer("1000");
    String body = "{\"symbol\":\"XAUUSD\",\"type\":\"market\",\"side\":\"buy\",\"lots\":\"0.242\",\"mode\":\"amount\",\"margin\":\"100\",\"clientIp\":\"9.9.9.9\","
        + "\"clientOrderId\":\"" + UUID.randomUUID() + "\"}";
    MockHttpServletResponse r = call(post("/api/trading/orders").header("X-Forwarded-For", "8.8.8.8"), c.cookie(), body, "100.99.7.77");
    assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
    assertThat(jdbc.queryForObject("SELECT client_ip FROM trading_order WHERE user_id = ?", String.class, c.id())).isEqualTo("100.99.7.77");
  }

  @Test
  void 默认下单方式_全局在交易参数页改_品种单独设置在品种页改_空字符串跟全局_客户端拿到的跟着变() throws Exception {
    Admin p = withRoles(role(Permission.PARAMS_VIEW, Permission.PARAMS_EDIT, Permission.SYMBOL_VIEW, Permission.SYMBOL_EDIT));
    Customer c = customer("10");
    assertThat(body(call(get("/api/admin/params"), p.cookie(), null)).get("defaultOrderMode").asString()).isEqualTo("lots");
    assertThat(call(put("/api/admin/params"), p.cookie(), "{\"defaultOrderMode\":\"amount\"}").getStatus()).as("要原因").isEqualTo(400);
    assertThat(call(put("/api/admin/params"), p.cookie(), "{\"defaultOrderMode\":\"max\",\"reason\":\"x\"}").getContentAsString()).contains("defaultOrderMode");
    JsonNode after = body(call(put("/api/admin/params"), p.cookie(), "{\"defaultOrderMode\":\"amount\",\"reason\":\"全部按金额\"}"));
    assertThat(after.get("defaultOrderMode").asString()).isEqualTo("amount");
    assertThat(after.get("marginCallLevel").asString()).as("没传的不改").isNotBlank();
    assertThat(symbolMode(c, "EURUSD")).isEqualTo("amount");

    // 品种单独设置：EURUSD 按手数；空字符串 = 跟全局
    JsonNode eur = body(call(put("/api/admin/symbols/EURUSD"), p.cookie(), "{\"defaultOrderMode\":\"lots\",\"reason\":\"外汇按手数\"}"));
    assertThat(eur.get("defaultOrderMode").asString()).isEqualTo("lots");
    assertThat(symbolMode(c, "EURUSD")).isEqualTo("lots");
    assertThat(call(put("/api/admin/symbols/EURUSD"), p.cookie(), "{\"defaultOrderMode\":\"both\",\"reason\":\"x\"}").getStatus()).isEqualTo(400);
    JsonNode follow = body(call(put("/api/admin/symbols/EURUSD"), p.cookie(), "{\"defaultOrderMode\":\"\",\"reason\":\"跟全局\"}"));
    assertThat(follow.get("defaultOrderMode").isNull()).isTrue();
    assertThat(symbolMode(c, "EURUSD")).isEqualTo("amount");
    // 黄金（V53 单独设成按金额）
    assertThat(body(call(get("/api/admin/symbols?keyword=XAUUSD"), p.cookie(), null)).get("items").get(0).get("defaultOrderMode").asString()).isEqualTo("amount");
    assertThat(audits("params.update")).isNotEmpty();
  }

  static String hex64() {
    return (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "");
  }

  String symbolMode(Customer c, String code) throws Exception {
    for (JsonNode s : body(call(get("/api/market/symbols"), c.cookie(), null))) if (s.get("code").asString().equals(code)) return s.get("defaultOrderMode").asString();
    throw new AssertionError("没有品种 " + code);
  }

  /** 一笔待审核提现（按 AdminOpsTest 的写法），返回对外编号 */
  long withdrawal(long uid) {
    LocalDateTime now = LocalDateTime.now();
    jdbc.update("INSERT INTO wallet_withdrawal (public_no, user_id, network, address, amount, fee, status, cooling_ends_at, created_at) VALUES (?, ?, 'BSC', ?, 50, 0.5, "
        + "'REVIEWING', ?, ?)", -System.nanoTime(), uid, "0x" + "ab".repeat(20), now, now);
    long id = jdbc.queryForObject("SELECT MAX(id) FROM wallet_withdrawal WHERE user_id = ?", Long.class, uid);
    jdbc.update("UPDATE wallet_withdrawal SET public_no = id WHERE id = ?", id);
    return id;
  }
}
