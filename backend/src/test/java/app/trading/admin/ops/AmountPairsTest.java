package app.trading.admin.ops;

import static org.assertj.core.api.Assertions.assertThat;

import app.trading.trading.api.TradingAdminApi.AmountOpen;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** 对敲配对的纯计算（12/01 按金额）：候选（时间窗口、同品种、反方向、不同客户）、关联（IP 段、设备、KYC）、IP 段。 */
class AmountPairsTest {

  static final LocalDateTime T0 = LocalDateTime.parse("2026-12-01T10:00:00");

  static AmountOpen open(long no, long user, String symbol, String side, int minutes, String ip) {
    return new AmountOpen(no, user, symbol, side, new BigDecimal("100000"), new BigDecimal("100"), T0.plusMinutes(minutes), ip);
  }

  @Test
  void 候选_同品种反方向不同客户_相隔不超过窗口_同一客户或同方向或别的品种不算() {
    var a = open(1, 1, "XAUUSD", "BUY", 0, null);
    var b = open(2, 2, "XAUUSD", "SELL", 10, null);
    var late = open(3, 3, "XAUUSD", "SELL", 11, null);
    var same = open(4, 1, "XAUUSD", "SELL", 1, null);
    var dir = open(5, 4, "XAUUSD", "BUY", 1, null);
    var other = open(6, 5, "US500", "SELL", 1, null);
    // 顺序打乱也一样（按开仓时间排）
    var cs = AmountRiskOps.candidates(List.of(late, other, b, dir, same, a), Duration.ofMinutes(10), null);
    assertThat(cs).extracting(c -> c.a().positionNo() + "-" + c.b().positionNo())
        .containsExactlyInAnyOrder("1-2", "5-4" /* 客户 4 买、客户 1 卖 */, "5-2", "5-3");
  }

  @Test
  void 候选_指定客户时只要有一边是这个客户() {
    var a = open(1, 1, "XAUUSD", "BUY", 0, null);
    var b = open(2, 2, "XAUUSD", "SELL", 1, null);
    var c = open(3, 3, "XAUUSD", "BUY", 2, null);
    var cs = AmountRiskOps.candidates(List.of(a, b, c), Duration.ofMinutes(10), 1L);
    assertThat(cs).extracting(x -> x.a().positionNo() + "-" + x.b().positionNo()).containsExactly("1-2");
  }

  @Test
  void 关联_IP段_设备_KYC_可以同时有多种_都没有为空() {
    var c = new AmountRiskOps.Candidate(open(1, 1, "XAUUSD", "BUY", 0, "203.0.113.7"), open(2, 2, "XAUUSD", "SELL", 1, "203.0.113.200"));
    Map<Long, String> docs = Map.of(1L, "PASSPORT:G1", 2L, "PASSPORT:G1");
    Map<Long, Set<String>> devices = Map.of(1L, Set.of("x", "y"), 2L, Set.of("y"));
    assertThat(AmountRiskOps.links(c, docs, devices)).containsExactly("ip", "device", "kyc");
    var none = new AmountRiskOps.Candidate(open(1, 1, "XAUUSD", "BUY", 0, "203.0.113.7"), open(2, 2, "XAUUSD", "SELL", 1, "203.0.114.7"));
    assertThat(AmountRiskOps.links(none, Map.of(1L, "PASSPORT:G1", 2L, "ID_CARD:G1"), Map.of(1L, Set.of("x"), 2L, Set.of("z")))).isEmpty();
    var noIp = new AmountRiskOps.Candidate(open(1, 1, "XAUUSD", "BUY", 0, null), open(2, 2, "XAUUSD", "SELL", 1, null));
    assertThat(AmountRiskOps.links(noIp, Map.of(), Map.of())).as("以前的订单没有 IP：不算同一网段").isEmpty();
  }

  @Test
  void IP段_IPv4取前3段_IPv6取前64位_映射地址按IPv4_不是IP字面量为空() {
    assertThat(AmountRiskOps.ipPrefix("203.0.113.7")).isEqualTo("203.0.113.*");
    assertThat(AmountRiskOps.ipPrefix("2001:db8:aa:1::5")).isEqualTo("2001:db8:aa:1::/64");
    assertThat(AmountRiskOps.ipPrefix("2001:0db8:00aa:0001:ffff::1")).isEqualTo("2001:db8:aa:1::/64");
    assertThat(AmountRiskOps.ipPrefix("::ffff:203.0.113.7")).isEqualTo("203.0.113.*");
    assertThat(AmountRiskOps.ipPrefix(null)).isNull();
    assertThat(AmountRiskOps.ipPrefix("example.com")).as("不查 DNS").isNull();
    assertThat(AmountRiskOps.ipPrefix("999.1.1.1")).isNull();
  }
}
