package app.trading.trading.order;

import static org.assertj.core.api.Assertions.assertThat;

import app.trading.common.config.ConfigKey;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 11/30 外汇初始限额（Amos 批准外汇接 biquote 时的安全措施第 3 条，迁移 V47）：外汇品种（类别 fx）单笔名义价值上限 2,000 USD、
 * 一个客户外汇持仓 + 挂单合计上限 10,000 USD，超过拒单（12/02 Amos 选 2A 起分开报 FX_ORDER_LIMIT、FX_USER_LIMIT，带上限和还能下多少；以前都是 POSITION_LIMIT）；系统配置改了立即生效；其他类别不受影响。
 * EURJPY 0.01 手 ≈ 0.01 × 100,000 × 176.42 ÷ 151.85 ≈ 1,162 USD。
 */
class FxLimitTest extends TradingTestSupport {

  @BeforeEach
  void defaults() {
    // 用迁移 V47 写入的默认值（父类为了别的测试放宽了，这里改回来）
    config.setBySystem(ConfigKey.RISK_FX_MAX_ORDER_USD, "2000", LocalDateTime.now());
    config.setBySystem(ConfigKey.RISK_FX_MAX_USER_USD, "10000", LocalDateTime.now());
  }

  @Test
  void 迁移写入的默认值是2000和10000() {
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM flyway_schema_history WHERE version = '47' AND success = 1", Integer.class)).isEqualTo(1);
    assertThat(ConfigKey.of("risk.fx.maxOrderUsd")).contains(ConfigKey.RISK_FX_MAX_ORDER_USD);
    assertThat(ConfigKey.RISK_FX_MAX_ORDER_USD.configPage).as("在系统配置页可以改").isTrue();
    assertThat(ConfigKey.RISK_FX_MAX_USER_USD.configPage).isTrue();
    assertThat(OrderService.FX_MAX_ORDER_DEFAULT).isEqualByComparingTo("2000");
    assertThat(OrderService.FX_MAX_USER_DEFAULT).isEqualByComparingTo("10000");
  }

  @Test
  void 单笔超过2000拒单_黄金不受影响_改配置后立即生效() {
    long uid = newUser("100000");
    assertThat(code(() -> orders.place(uid, market("EURJPY", "buy", "0.01", 100)))).as("约 1,162 USD").isEqualTo("OK");
    assertThat(code(() -> orders.place(uid, market("EURJPY", "buy", "0.02", 100)))).as("约 2,324 USD").isEqualTo("FX_ORDER_LIMIT");
    assertThat(code(() -> orders.place(uid, new PlaceOrder("EURJPY", "limit", "buy", "0.02", 100, "170.000", null, null, UUID.randomUUID().toString()))))
        .as("限价挂单同样检查").isEqualTo("FX_ORDER_LIMIT");
    assertThat(code(() -> orders.place(uid, market("XAUUSD", "buy", "0.10", 100)))).as("黄金约 4 万 USD，不是外汇").isEqualTo("OK");
    config.setBySystem(ConfigKey.RISK_FX_MAX_ORDER_USD, "5000", LocalDateTime.now());
    assertThat(code(() -> orders.place(uid, market("EURJPY", "buy", "0.02", 100)))).isEqualTo("OK");
  }

  @Test
  void 一个客户外汇持仓加挂单合计超过10000拒单_平仓后又能下() {
    long uid = newUser("100000");
    for (int i = 0; i < 7; i++) assertThat(code(() -> orders.place(uid, market("EURJPY", "buy", "0.01", 100)))).isEqualTo("OK");
    // 挂单也算：约 0.01 × 100,000 × 170 ÷ 151.85 ≈ 1,120
    assertThat(code(() -> orders.place(uid, new PlaceOrder("EURJPY", "limit", "buy", "0.01", 100, "170.000", null, null, UUID.randomUUID().toString()))))
        .isEqualTo("OK");
    BigDecimal fx = jdbc.queryForObject("SELECT SUM(notional_usd) FROM trading_position WHERE user_id = ? AND status = 'OPEN'", BigDecimal.class, uid)
        .add(jdbc.queryForObject("SELECT SUM(notional_usd) FROM trading_order WHERE user_id = ? AND status = 'PENDING'", BigDecimal.class, uid));
    assertThat(fx).isBetween(new BigDecimal("9000"), new BigDecimal("9300"));
    assertThat(code(() -> orders.place(uid, market("EURJPY", "buy", "0.01", 100)))).as("再加约 1,162 超过 10,000").isEqualTo("FX_USER_LIMIT");
    assertThat(code(() -> orders.place(uid, market("XAUUSD", "buy", "0.10", 100)))).as("黄金不算外汇合计").isEqualTo("OK");
    // 撤掉挂单就又有额度
    long pending = jdbc.queryForObject("SELECT id FROM trading_order WHERE user_id = ? AND status = 'PENDING'", Long.class, uid);
    orders.cancel(uid, pending);
    assertThat(code(() -> orders.place(uid, market("EURJPY", "buy", "0.01", 100)))).isEqualTo("OK");
  }

  @Test
  void 改挂单_改大手数超过单笔上限拒绝_不算被改的这一笔本身的旧值() {
    long uid = newUser("100000");
    var r = orders.place(uid, new PlaceOrder("EURJPY", "limit", "buy", "0.01", 100, "170.000", null, null, UUID.randomUUID().toString()));
    long id = orderId(r.id());
    assertThat(code(() -> orders.modify(uid, id, new OrderService.ModifyOrder("170.000", "0.02", null, null)))).isEqualTo("FX_ORDER_LIMIT");
    for (int i = 0; i < 7; i++) orders.place(uid, market("EURJPY", "buy", "0.01", 100));
    // 合计约 7 × 1,162 + 1,120 ≈ 9,250：把挂单改成价格 171（≈1,126）不超过 10,000，旧值不重复算
    assertThat(code(() -> orders.modify(uid, id, new OrderService.ModifyOrder("171.000", "0.01", null, null)))).isEqualTo("OK");
  }

  static app.trading.common.error.BizException biz(Runnable r) {
    try {
      r.run();
    } catch (app.trading.common.error.BizException e) {
      return e;
    }
    throw new AssertionError("没有拒单");
  }

  @Test
  void 拒单带上限和还能下多少_改单同样_单客户300万上限仍是POSITION_LIMIT() {
    long uid = newUser("100000");
    var single = biz(() -> orders.place(uid, market("EURJPY", "buy", "0.02", 100)));
    assertThat(single.code()).isEqualTo("FX_ORDER_LIMIT");
    assertThat(single.details()).containsExactlyEntriesOf(java.util.Map.of("limitUsd", "2000"));
    for (int i = 0; i < 7; i++) orders.place(uid, market("EURJPY", "buy", "0.01", 100));
    BigDecimal used = jdbc.queryForObject("SELECT SUM(notional_usd) FROM trading_position WHERE user_id = ? AND status = 'OPEN'", BigDecimal.class, uid);
    BigDecimal room = new BigDecimal("10000").subtract(used).setScale(2, java.math.RoundingMode.DOWN);
    var r = orders.place(uid, new PlaceOrder("EURJPY", "limit", "buy", "0.01", 100, "170.000", null, null, UUID.randomUUID().toString()));
    BigDecimal pend = jdbc.queryForObject("SELECT notional_usd FROM trading_order WHERE user_id = ? AND status = 'PENDING'", BigDecimal.class, uid);
    var total = biz(() -> orders.place(uid, market("EURJPY", "buy", "0.01", 100)));
    assertThat(total.code()).isEqualTo("FX_USER_LIMIT");
    assertThat(total.details()).containsEntry("limitUsd", "10000");
    assertThat(new BigDecimal(total.details().get("remainingUsd"))).isEqualByComparingTo(new BigDecimal("10000").subtract(used).subtract(pend).setScale(2, java.math.RoundingMode.DOWN));
    // 改单：不算被改的这一笔自己，还能下 = 上限 − 持仓
    var mod = biz(() -> orders.modify(uid, orderId(r.id()), new OrderService.ModifyOrder("170.000", "0.02", null, null)));
    assertThat(mod.code()).isEqualTo("FX_ORDER_LIMIT");
    config.setBySystem(ConfigKey.RISK_FX_MAX_ORDER_USD, "5000", LocalDateTime.now());
    var mod2 = biz(() -> orders.modify(uid, orderId(r.id()), new OrderService.ModifyOrder("170.000", "0.02", null, null)));
    assertThat(mod2.code()).isEqualTo("FX_USER_LIMIT");
    assertThat(new BigDecimal(mod2.details().get("remainingUsd"))).isEqualByComparingTo(room);
    // 外汇限额都满足、但超过单客户持仓上限：仍是 POSITION_LIMIT
    config.setBySystem(ConfigKey.RISK_PER_USER_LIMIT, "10000", LocalDateTime.now());
    try {
      assertThat(code(() -> orders.place(uid, market("XAUUSD", "buy", "0.10", 100)))).isEqualTo("POSITION_LIMIT");
    } finally {
      config.setBySystem(ConfigKey.RISK_PER_USER_LIMIT, "3000000", LocalDateTime.now());
    }
  }

  @Test
  void 接口_拒单的details_账户接口带外汇限额和已用() throws Exception {
    jakarta.servlet.http.Cookie c = login();
    String bad = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/trading/orders").cookie(c)
        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
        .content("{\"symbol\":\"EURJPY\",\"type\":\"market\",\"side\":\"buy\",\"lots\":\"0.02\",\"leverage\":100,\"clientOrderId\":\"fx-1\"}"))
        .andReturn().getResponse().getContentAsString();
    assertThat(bad).contains("\"code\":\"FX_ORDER_LIMIT\"").contains("\"details\":{\"limitUsd\":\"2000\"}");
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/trading/orders").cookie(c)
        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
        .content("{\"symbol\":\"EURJPY\",\"type\":\"market\",\"side\":\"buy\",\"lots\":\"0.01\",\"leverage\":100,\"clientOrderId\":\"fx-2\"}"));
    String acc = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/trading/account").cookie(c)).andReturn().getResponse()
        .getContentAsString();
    assertThat(acc).containsPattern("\"fx\":\\{\"maxOrderUsd\":\"2000\",\"maxUserUsd\":\"10000\",\"usedUsd\":\"11\\d\\d\\.\\d+\"\\}");
    // 其他业务错误不带 details
    assertThat(mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/trading/orders").cookie(c)
        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
        .content("{\"symbol\":\"XAUUSD\",\"type\":\"market\",\"side\":\"buy\",\"lots\":\"80\",\"leverage\":100,\"clientOrderId\":\"fx-3\"}"))
        .andReturn().getResponse().getContentAsString()).doesNotContain("details");
  }
}
