package app.trading.admin.ops;

import static org.assertj.core.api.Assertions.assertThat;

import app.trading.trading.api.TradingAdminApi.AmountOpen;
import app.trading.trading.api.TradingAdminApi.AmountPair;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * 对敲配对的纯计算（12/01 按金额）：关联（IP 段、设备、KYC）、IP 段，以及 PR #88 审查后的规则——
 * 内网 / 本机 / Docker / 链路本地 / 运营商级 NAT 地址不算；没开真实 IP 时不按 IP 配对；同一网段超过 5 个客户（公共出口）不算。
 * 候选（同品种、反方向、时间窗口）在库里筛，测试在 AmountRiskTest。
 */
class AmountPairsTest {

  static final LocalDateTime T0 = LocalDateTime.parse("2026-12-01T10:00:00");

  static AmountOpen open(long no, long user, String side, String ip) {
    return new AmountOpen(no, user, "XAUUSD", side, new BigDecimal("100000"), new BigDecimal("100"), T0, ip);
  }

  static AmountPair pair(long ua, String ipa, long ub, String ipb) {
    return new AmountPair(open(ua * 10, ua, "BUY", ipa), open(ub * 10, ub, "SELL", ipb));
  }

  @Test
  void 关联_IP段_设备_KYC_可以同时有多种_都没有为空() {
    var c = pair(1, "203.0.113.7", 2, "203.0.113.200");
    Map<Long, String> docs = Map.of(1L, "PASSPORT:G1", 2L, "PASSPORT:G1");
    Map<Long, Set<String>> devices = Map.of(1L, Set.of("x", "y"), 2L, Set.of("y"));
    Set<String> usable = AmountRiskOps.usablePrefixes(List.of(c), true);
    assertThat(AmountRiskOps.links(c, docs, devices, usable)).containsExactly("ip", "device", "kyc");
    var none = pair(1, "203.0.113.7", 2, "203.0.114.7");
    assertThat(AmountRiskOps.links(none, Map.of(1L, "PASSPORT:G1", 2L, "ID_CARD:G1"), Map.of(1L, Set.of("x"), 2L, Set.of("z")),
        AmountRiskOps.usablePrefixes(List.of(none), true))).isEmpty();
    var noIp = pair(1, null, 2, null);
    assertThat(AmountRiskOps.links(noIp, Map.of(), Map.of(), Set.of())).as("以前的订单没有 IP：不算同一网段").isEmpty();
  }

  @Test
  void 没开真实IP时不按IP配对_设备和KYC照常() {
    var c = pair(1, "203.0.113.7", 2, "203.0.113.8");
    Set<String> usable = AmountRiskOps.usablePrefixes(List.of(c), false);
    assertThat(usable).isEmpty();
    assertThat(AmountRiskOps.links(c, Map.of(1L, "P:1", 2L, "P:1"), Map.of(), usable)).containsExactly("kyc");
  }

  @Test
  void 同一网段超过5个客户_当成公共出口_不按IP配对_5个以内照常() {
    List<AmountPair> five = new ArrayList<>();
    for (long u = 2; u <= 5; u++) five.add(pair(1, "198.51.100.1", u, "198.51.100." + u));
    assertThat(AmountRiskOps.usablePrefixes(five, true)).containsExactly("198.51.100.*");
    List<AmountPair> six = new ArrayList<>(five);
    six.add(pair(6, "198.51.100.6", 7, "203.0.113.9"));
    assertThat(AmountRiskOps.usablePrefixes(six, true)).as("198.51.100.* 有 1～6 共 6 个客户").containsExactly("203.0.113.*");
    assertThat(AmountRiskOps.links(six.getFirst(), Map.of(), Map.of(), AmountRiskOps.usablePrefixes(six, true))).isEmpty();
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

  @Test
  void 不能代表客户的地址不算_内网_Docker_本机_链路本地_运营商NAT_IPv6本地() {
    for (String ip : List.of("10.1.2.3", "172.17.0.1", "172.31.255.1", "192.168.1.5", "127.0.0.1", "169.254.1.1", "100.64.0.1", "100.127.9.9", "0.0.0.0",
        "::1", "fd00::1", "fc12:3::1", "fe80::1", "::ffff:10.0.0.1", "224.0.0.1")) {
      assertThat(AmountRiskOps.ipPrefix(ip)).as(ip).isNull();
    }
    assertThat(AmountRiskOps.ipPrefix("172.32.0.1")).isEqualTo("172.32.0.*");
    assertThat(AmountRiskOps.ipPrefix("100.128.0.1")).isEqualTo("100.128.0.*");
    var gw = pair(1, "172.18.0.1", 2, "172.18.0.1");
    assertThat(AmountRiskOps.links(gw, Map.of(), Map.of(), AmountRiskOps.usablePrefixes(List.of(gw), true))).as("网关地址").isEmpty();
  }
}
