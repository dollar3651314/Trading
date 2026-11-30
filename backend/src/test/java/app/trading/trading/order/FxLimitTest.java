package app.trading.trading.order;

import static org.assertj.core.api.Assertions.assertThat;

import app.trading.common.config.ConfigKey;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 11/30 外汇初始限额（Amos 批准外汇接 biquote 时的安全措施第 3 条，迁移 V47）：外汇品种（类别 fx）单笔名义价值上限 2,000 USD、
 * 一个客户外汇持仓 + 挂单合计上限 10,000 USD，超过拒单 POSITION_LIMIT；系统配置改了立即生效；其他类别不受影响。
 * EURJPY 0.01 手 ≈ 0.01 × 100,000 × 176.42 ÷ 151.85 ≈ 1,162 USD。
 */
class FxLimitTest extends TradingTestSupport {

  @BeforeEach
  void defaults() {
    // 用迁移 V47 写入的默认值（父类为了别的测试放宽了，这里改回来）
    config.setBySystem(ConfigKey.RISK_FX_MAX_ORDER_USD, "2000", LocalDateTime.now());
    config.setBySystem(ConfigKey.RISK_FX_MAX_USER_USD, "10000", LocalDateTime.now());
  }

  @AfterEach
  void restore() {
    fxLimitsOutOfTheWay();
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
    assertThat(code(() -> orders.place(uid, market("EURJPY", "buy", "0.02", 100)))).as("约 2,324 USD").isEqualTo("POSITION_LIMIT");
    assertThat(code(() -> orders.place(uid, new PlaceOrder("EURJPY", "limit", "buy", "0.02", 100, "170.000", null, null, UUID.randomUUID().toString()))))
        .as("限价挂单同样检查").isEqualTo("POSITION_LIMIT");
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
    assertThat(code(() -> orders.place(uid, market("EURJPY", "buy", "0.01", 100)))).as("再加约 1,162 超过 10,000").isEqualTo("POSITION_LIMIT");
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
    assertThat(code(() -> orders.modify(uid, id, new OrderService.ModifyOrder("170.000", "0.02", null, null)))).isEqualTo("POSITION_LIMIT");
    for (int i = 0; i < 7; i++) orders.place(uid, market("EURJPY", "buy", "0.01", 100));
    // 合计约 7 × 1,162 + 1,120 ≈ 9,250：把挂单改成价格 171（≈1,126）不超过 10,000，旧值不重复算
    assertThat(code(() -> orders.modify(uid, id, new OrderService.ModifyOrder("171.000", "0.01", null, null)))).isEqualTo("OK");
  }
}
