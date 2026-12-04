package app.trading.trading.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import app.trading.common.config.ConfigKey;
import app.trading.common.error.ValidationException;
import jakarta.servlet.http.Cookie;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

/**
 * 12/01 "按金额"下单（Amos 批技术方案 amount-mode/tech-plan.md）：客户填本金 + 手数（客户端由金额换算），服务端按成交价算名义价值、倍数、手续费、
 * 强平价（维持保证金率 0：亏光本金就强平），不收客户端的杠杆，不设杠杆上限；300 万上限、品种手数、外汇限额照旧。
 * 价格：XAUUSD 原始 4126.35 / 4126.75，客户价 4126.25 / 4126.85；合约 100；手续费率 0.005%。黄金最小手数、步长 0.001（V53）。
 */
class AmountModeTest extends TradingTestSupport {

  @Autowired PositionService positions;
  @Autowired MatchingEngine engine;

  /** 黄金手数参数按 V53（别的测试类改过也恢复） */
  @org.junit.jupiter.api.BeforeEach
  void goldLots() {
    jdbc.update("UPDATE market_symbol SET min_lots = 0.001, lot_step = 0.001 WHERE code = 'XAUUSD'");
    catalog.reload();
  }

  static PlaceOrder amount(String side, String lots, String margin, Integer leverage) {
    return new PlaceOrder("XAUUSD", "market", side, lots, leverage, null, null, null, UUID.randomUUID().toString(), "amount", margin);
  }

  @Test
  void 按金额市价买入_保证金等于本金_倍数按成交价算_维持保证金率0_强平价是亏光本金的价格() {
    long uid = newUser("1000");
    var r = orders.place(uid, amount("buy", "0.242", "100", null));
    assertThat(r.kind()).isEqualTo("filled");
    PositionRow p = orders.positions(uid).getFirst();
    // 名义 4126.85 × 0.242 × 100 = 99,869.77；倍数 ÷ 100 = 998.6977 → 998.70
    assertThat(p.orderMode).isEqualTo("AMOUNT");
    assertThat(p.margin).isEqualByComparingTo("100");
    assertThat(p.notionalUsd).isEqualByComparingTo("99869.77");
    assertThat(p.leverage).isEqualByComparingTo("998.70");
    assertThat(p.maintenanceMarginRate).isEqualByComparingTo("0");
    // 强平价 = 4126.85 − 100 ÷ (0.242 × 100) = 4122.7177… → 4122.72
    assertThat(p.liquidationPrice).isEqualByComparingTo("4122.72");
    // 手续费 99,869.77 × 0.005% = 4.9934885，从余额扣
    assertThat(p.fee).isEqualByComparingTo("4.9934885");
    assertThat(bucket(uid, "balance")).isEqualByComparingTo("995.0065115");
    var o = jdbc.queryForMap("SELECT order_mode, margin_amount, leverage FROM trading_order WHERE user_id = ?", uid);
    assertThat(o.get("order_mode")).isEqualTo("AMOUNT");
    assertThat((BigDecimal) o.get("margin_amount")).isEqualByComparingTo("100");
    assertThat((BigDecimal) o.get("leverage")).isEqualByComparingTo("998.70");
  }

  @Test
  void 攻击_客户端自己传杠杆_一律不看_倍数由服务端算_不设杠杆上限() {
    long uid = newUser("1000");
    // 传 1：如果被当成杠杆，保证金要 99,869.77，余额不够；传 5000：超过品种上限 200 也不报 LEVERAGE_EXCEEDED
    orders.place(uid, amount("buy", "0.242", "100", 1));
    orders.place(uid, amount("sell", "0.242", "100", 5000));
    assertThat(orders.positions(uid)).hasSize(2).allSatisfy(p -> {
      assertThat(p.margin).isEqualByComparingTo("100");
      assertThat(p.leverage.compareTo(new BigDecimal("990"))).isPositive();
    });
  }

  @Test
  void 攻击_本金0点01配巨额名义_受300万和手续费约束_一开仓就强平时亏损封顶本金() throws Exception {
    long uid = newUser("200");
    // 7 手 = 2,888,795（< 300 万）；手续费 144.43975 要从可用里付
    assertThat(code(() -> orders.place(uid, amount("buy", "8", "0.01", null)))).as("8 手超过 300 万").isEqualTo("POSITION_LIMIT");
    long poor = newUser("100");
    assertThat(code(() -> orders.place(poor, amount("buy", "7", "0.01", null)))).as("付不起手续费").isEqualTo("INSUFFICIENT_BALANCE");
    orders.place(uid, amount("buy", "7", "0.01", null));
    PositionRow p = orders.positions(uid).getFirst();
    assertThat(p.leverage).isEqualByComparingTo("288879500.00");
    assertThat(p.liquidationPrice).as("4126.85 − 0.01 ÷ 700，按 2 位小数").isEqualByComparingTo("4126.85");
    // 撮合引擎：bid 4126.25 已经越过强平价 → 强平，亏损封顶本金 0.01（点差造成的 420 由平台承担，客户不欠钱）
    engine.setEnabled(true);
    try {
      quote("XAUUSD", "4126.35", "4126.75");
      await(() -> orders.positions(uid).isEmpty());
    } finally {
      engine.setEnabled(false);
    }
    var closed = jdbc.queryForMap("SELECT close_reason, realized_pnl FROM trading_position WHERE user_id = ?", uid);
    assertThat(closed.get("close_reason")).isEqualTo("LIQUIDATED");
    assertThat((BigDecimal) closed.get("realized_pnl")).isEqualByComparingTo("-0.01");
    assertThat(bucket(uid, "balance")).isEqualByComparingTo("55.55025");
  }

  static void await(BooleanSupplier ok) throws InterruptedException {
    long t0 = System.nanoTime();
    while (!ok.getAsBoolean()) {
      if (System.nanoTime() - t0 > 3_000_000_000L) throw new AssertionError("3 秒内没有完成");
      Thread.sleep(5);
    }
  }

  @Test
  void 下单金额小于本金_AMOUNT_BELOW_MARGIN_字段错误() {
    long uid = newUser("1000");
    // 0.001 手 = 412.685 < 本金 500
    assertThat(code(() -> orders.place(uid, amount("buy", "0.001", "500", null)))).isEqualTo("AMOUNT_BELOW_MARGIN");
    assertThatThrownBy(() -> orders.place(uid, new PlaceOrder("XAUUSD", "limit", "buy", "0.100", null, "4100.00", null, null, "a1", "amount", "100")))
        .isInstanceOfSatisfying(ValidationException.class, e -> assertThat(e.fields()).containsExactly(new ValidationException.Field("type", "amountMarketOnly")));
    assertThatThrownBy(() -> orders.place(uid, amount("buy", "0.100", null, null)))
        .isInstanceOfSatisfying(ValidationException.class, e -> assertThat(e.fields()).containsExactly(new ValidationException.Field("margin", "required")));
    assertThatThrownBy(() -> orders.place(uid, amount("buy", "0.100", "1.234", null)))
        .isInstanceOfSatisfying(ValidationException.class, e -> assertThat(e.fields()).containsExactly(new ValidationException.Field("margin", "amountDigits")));
    assertThatThrownBy(() -> orders.place(uid, amount("buy", "0.0005", "100", null)))
        .isInstanceOfSatisfying(ValidationException.class, e -> assertThat(e.fields()).extracting(ValidationException.Field::code).contains("lotsMin"));
    assertThat(orders.positions(uid)).isEmpty();
  }

  @Test
  void 黄金最小手数和步长0点001_按手数也一样() {
    long uid = newUser("1000");
    assertThat(orders.place(uid, market("XAUUSD", "buy", "0.001", 100)).kind()).isEqualTo("filled");
    assertThatThrownBy(() -> orders.place(uid, market("XAUUSD", "buy", "0.0015", 100)))
        .isInstanceOfSatisfying(ValidationException.class, e -> assertThat(e.fields()).containsExactly(new ValidationException.Field("lots", "lotsStep")));
    PositionRow p = orders.positions(uid).getFirst();
    assertThat(p.orderMode).isEqualTo("LOTS");
    assertThat(p.leverage).isEqualByComparingTo("100");
  }

  @Test
  void 部分平仓_拆出来的行也是按金额_剩下的强平价按维持保证金率0重算() {
    long uid = newUser("1000");
    orders.place(uid, amount("buy", "0.242", "100", null));
    PositionRow p = orders.positions(uid).getFirst();
    positions.close(uid, p.id, "0.121");
    PositionRow left = orders.positions(uid).getFirst();
    assertThat(left.orderMode).isEqualTo("AMOUNT");
    assertThat(left.margin).isEqualByComparingTo("50");
    // 4126.85 − 50 ÷ 12.1 = 4122.7177… → 4122.72（按比例拆分强平价不变）
    assertThat(left.liquidationPrice).isEqualByComparingTo("4122.72");
    assertThat(jdbc.queryForObject("SELECT order_mode FROM trading_position WHERE parent_id = ?", String.class, p.id)).isEqualTo("AMOUNT");
  }

  @Test
  void 接口_手数按实际精度返回_0点242不会变成0点24_部分平仓的平掉和剩下也一样() throws Exception {
    Cookie c = login();
    mvc.perform(post("/api/trading/orders").cookie(c).contentType(MediaType.APPLICATION_JSON)
        .content("{\"symbol\":\"XAUUSD\",\"type\":\"market\",\"side\":\"buy\",\"lots\":\"0.242\",\"mode\":\"amount\",\"margin\":\"100\",\"clientOrderId\":\"lot-1\"}"));
    String pos = mvc.perform(get("/api/trading/positions").cookie(c)).andReturn().getResponse().getContentAsString();
    assertThat(pos).contains("\"lots\":\"0.242\"");
    String id = pos.replaceAll("(?s).*?\"id\":\"(\\d+)\".*", "$1");
    String closed = mvc.perform(post("/api/trading/positions/" + id + "/close").cookie(c).contentType(MediaType.APPLICATION_JSON).content("{\"lots\":\"0.121\"}"))
        .andReturn().getResponse().getContentAsString();
    assertThat(closed).contains("\"closedLots\":\"0.121\"").contains("\"remainingLots\":\"0.121\"");
    String history = mvc.perform(get("/api/trading/history").cookie(c)).andReturn().getResponse().getContentAsString();
    assertThat(history).contains("\"lots\":\"0.121\"");
    // 按手数的两位小数照旧（0.10 不是 0.1）
    assertThat(PositionService.lotsText(new BigDecimal("0.1"))).isEqualTo("0.10");
    assertThat(PositionService.lotsText(new BigDecimal("0.00100000"))).isEqualTo("0.001");
    assertThat(PositionService.lotsText(new BigDecimal("2"))).isEqualTo("2.00");
  }

  @Test
  void 追加保证金_按金额的倍数跟着重算_按手数不变() {
    long uid = newUser("1000");
    orders.place(uid, amount("buy", "0.242", "100", null));
    orders.place(uid, market("XAUUSD", "buy", "0.010", 100));
    var ps = orders.positions(uid);
    PositionRow am = ps.stream().filter(p -> "AMOUNT".equals(p.orderMode)).findFirst().orElseThrow();
    PositionRow lt = ps.stream().filter(p -> "LOTS".equals(p.orderMode)).findFirst().orElseThrow();
    positions.addMargin(uid, am.id, "100");
    positions.addMargin(uid, lt.id, "10");
    var after = orders.positions(uid);
    // PositionRow.id 是 Long：按值比（equals），不能用 ==（只有 -128～127 的 Long 是同一个缓存对象，id 一大就永远找不到）
    // 名义 99,869.77 ÷ 200 = 499.35
    assertThat(after.stream().filter(p -> am.id.equals(p.id)).findFirst().orElseThrow().leverage).isEqualByComparingTo("499.35");
    assertThat(jdbc.queryForObject("SELECT leverage FROM trading_position WHERE id = ?", BigDecimal.class, am.id)).isEqualByComparingTo("499.35");
    assertThat(after.stream().filter(p -> lt.id.equals(p.id)).findFirst().orElseThrow().leverage).isEqualByComparingTo("100");
  }

  @Test
  void mode只认lots和amount_别的值报字段错误_不当成按手数() {
    long uid = newUser("1000");
    for (String bad : new String[] {"amt", "AMOUNTS", ""}) {
      assertThatThrownBy(() -> orders.place(uid, new PlaceOrder("XAUUSD", "market", "buy", "0.010", 100, null, null, null, UUID.randomUUID().toString(), bad, null)))
          .as(bad).isInstanceOfSatisfying(ValidationException.class, e -> assertThat(e.fields()).contains(new ValidationException.Field("mode", "invalid")));
    }
    assertThat(orders.place(uid, new PlaceOrder("XAUUSD", "market", "buy", "0.010", 100, null, null, null, UUID.randomUUID().toString(), "LOTS", null)).kind())
        .isEqualTo("filled");
    assertThat(orders.positions(uid)).hasSize(1);
  }

  @Test
  void 接口_按金额下单_持仓返回小数倍数和下单方式_品种返回默认下单方式() throws Exception {
    Cookie c = login();
    String filled = mvc.perform(post("/api/trading/orders").cookie(c).contentType(MediaType.APPLICATION_JSON)
        .content("{\"symbol\":\"XAUUSD\",\"type\":\"market\",\"side\":\"buy\",\"lots\":\"0.242\",\"leverage\":3,\"mode\":\"AMOUNT\",\"margin\":\"100\",\"clientOrderId\":\"amt-1\"}"))
        .andReturn().getResponse().getContentAsString();
    assertThat(filled).contains("\"kind\":\"filled\"");
    mvc.perform(post("/api/trading/orders").cookie(c).contentType(MediaType.APPLICATION_JSON)
        .content("{\"symbol\":\"XAUUSD\",\"type\":\"market\",\"side\":\"buy\",\"lots\":\"0.010\",\"leverage\":100,\"clientOrderId\":\"amt-2\"}"));
    String pos = mvc.perform(get("/api/trading/positions").cookie(c)).andReturn().getResponse().getContentAsString();
    assertThat(pos).contains("\"leverage\":998.7,").contains("\"orderMode\":\"amount\"").contains("\"leverage\":100,").contains("\"orderMode\":\"lots\"")
        .contains("\"maintenanceMarginRate\":\"0\"");
    var bad = mvc.perform(post("/api/trading/orders").cookie(c).contentType(MediaType.APPLICATION_JSON)
        .content("{\"symbol\":\"XAUUSD\",\"type\":\"market\",\"side\":\"buy\",\"lots\":\"0.001\",\"mode\":\"amount\",\"margin\":\"500\",\"clientOrderId\":\"amt-3\"}"))
        .andReturn().getResponse();
    assertThat(bad.getStatus()).isEqualTo(400);
    assertThat(bad.getContentAsString()).contains("\"code\":\"AMOUNT_BELOW_MARGIN\"");

    String symbols = mvc.perform(get("/api/market/symbols").cookie(c)).andReturn().getResponse().getContentAsString();
    assertThat(symbols).contains("\"code\":\"XAUUSD\"").containsPattern("\"code\":\"XAUUSD\"[^}]*\"lotStep\":\"0.001\"[^}]*\"defaultOrderMode\":\"amount\"")
        .containsPattern("\"code\":\"EURUSD\"[^}]*\"defaultOrderMode\":\"lots\"");
    // 全局默认改成按金额：没有单独设置的品种跟着变
    config.setBySystem(ConfigKey.TRADING_DEFAULT_ORDER_MODE, "AMOUNT", LocalDateTime.now());
    try {
      symbols = mvc.perform(get("/api/market/symbols").cookie(c)).andReturn().getResponse().getContentAsString();
      assertThat(symbols).containsPattern("\"code\":\"EURUSD\"[^}]*\"defaultOrderMode\":\"amount\"");
    } finally {
      config.setBySystem(ConfigKey.TRADING_DEFAULT_ORDER_MODE, "LOTS", LocalDateTime.now());
    }
  }
}
