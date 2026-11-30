package app.trading.market.config;

import static org.assertj.core.api.Assertions.assertThat;

import app.trading.market.api.MarketApi;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * 11/30（迁移 V48，Amos 选 B）：交易时段按品种的时区解释（真实 MySQL、迁移后的品种表）。
 * 夏令时切换：美国 2026-11-01 回到冬令时、2027-03-14 进入夏令时。
 */
@SpringBootTest
@ActiveProfiles("test")
class SessionTimeZoneTest {

  @Autowired MarketApi market;
  @Autowired SymbolCatalog catalog;
  @Autowired JdbcTemplate jdbc;

  boolean open(String sym, String utc) {
    return market.isTradingOpen(sym, Instant.parse(utc));
  }

  @Test
  void 迁移V48_时区和时段() {
    Map<String, String> zones = new java.util.HashMap<>();
    jdbc.query("SELECT code, session_tz FROM market_symbol", rs -> {
      zones.put(rs.getString(1), rs.getString(2));
    });
    assertThat(zones).containsEntry("AAPL", "America/New_York").containsEntry("US30", "America/New_York").containsEntry("XBRUSD", "America/New_York")
        .containsEntry("HK50", "Asia/Hong_Kong").containsEntry("AUS200", "Australia/Sydney").containsEntry("EURUSD", "UTC").containsEntry("XAUUSD", "America/New_York")
        .containsEntry("XAGUSD", "America/New_York")
        .containsEntry("BTCUSD", "UTC");
    assertThat(jdbc.queryForList("SELECT CONCAT(day_of_week, ':', open_minute, '-', close_minute) FROM market_session WHERE symbol = 'XBRUSD' ORDER BY day_of_week, open_minute",
        String.class)).containsExactly("1:0-1020", "1:1200-1440", "2:0-1020", "2:1200-1440", "3:0-1020", "3:1200-1440", "4:0-1020", "4:1200-1440", "5:0-960",
            "7:1080-1440");
    assertThat(catalog.zone("AAPL")).isEqualTo(ZoneId.of("America/New_York"));
    assertThat(market.sessionZone("EURUSD")).isEqualTo(ZoneId.of("UTC"));
  }

  @Test
  void 美股按纽约时间开收盘_夏令时切换前后() {
    assertThat(open("AAPL", "2026-10-30T13:30:00Z")).as("夏天 UTC 13:30 = 纽约 09:30").isTrue();
    assertThat(open("AAPL", "2026-11-02T13:30:00Z")).as("冬天 UTC 13:30 = 纽约 08:30，盘前").isFalse();
    assertThat(open("AAPL", "2026-11-02T14:30:00Z")).isTrue();
    assertThat(open("AAPL", "2026-11-02T21:00:00Z")).isFalse();
    assertThat(open("AAPL", "2027-03-12T14:29:00Z")).isFalse();
    assertThat(open("AAPL", "2027-03-15T13:30:00Z")).isTrue();
  }

  @Test
  void 指数原油每天休市按纽约时间_布伦特17到20点() {
    assertThat(open("US30", "2026-11-02T22:30:00Z")).isFalse();
    assertThat(open("US30", "2026-11-02T23:00:00Z")).isTrue();
    assertThat(open("US30", "2027-03-15T21:30:00Z")).isFalse();
    assertThat(open("US30", "2027-03-15T22:00:00Z")).isTrue();
    assertThat(open("XBRUSD", "2026-11-03T00:59:00Z")).as("冬天 UTC 22:00～01:00 休市").isFalse();
    assertThat(open("XBRUSD", "2026-11-03T01:00:00Z")).isTrue();
    assertThat(open("US30", "2026-11-01T23:00:00Z")).as("切换日周日：纽约 18:00 = 冬天 UTC 23:00").isTrue();
    assertThat(open("US30", "2027-03-14T22:00:00Z")).as("切换日周日：纽约 18:00 = 夏天 UTC 22:00").isTrue();
  }

  @Test
  void 交易日按当地日期_同步给报价服务带上时区() {
    assertThat(market.isTradingDay("AAPL", LocalDate.parse("2026-11-02"))).isTrue();
    assertThat(market.isTradingDay("AAPL", LocalDate.parse("2026-11-01"))).as("周日").isFalse();
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> syms = (List<Map<String, Object>>) catalog.syncPayload().get("symbols");
    assertThat(syms).filteredOn(m -> "AAPL".equals(m.get("code"))).extracting(m -> m.get("sessionTz")).containsExactly("America/New_York");
    assertThat(syms).filteredOn(m -> "EURUSD".equals(m.get("code"))).extracting(m -> m.get("sessionTz")).containsExactly("UTC");
  }

  @Test
  void 黄金白银每天纽约1700到1800休市_每周开收盘冬天UTC和以前一样() {
    assertThat(jdbc.queryForList("SELECT CONCAT(day_of_week, ':', open_minute, '-', close_minute) FROM market_session WHERE symbol = 'XAUUSD' ORDER BY day_of_week, open_minute",
        String.class)).containsExactly("1:0-1020", "1:1080-1440", "2:0-1020", "2:1080-1440", "3:0-1020", "3:1080-1440", "4:0-1020", "4:1080-1440", "5:0-960",
            "7:1020-1440");
    assertThat(open("XAUUSD", "2026-11-01T22:00:00Z")).as("冬天周日 UTC 22:00 开，和以前一样").isTrue();
    assertThat(open("XAUUSD", "2026-11-02T22:30:00Z")).isFalse();
    assertThat(open("XAUUSD", "2026-11-06T21:00:00Z")).as("冬天周五 UTC 21:00 收，和以前一样").isFalse();
    assertThat(open("XAGUSD", "2027-03-15T21:30:00Z")).isFalse();
    assertThat(open("XAGUSD", "2027-03-15T22:00:00Z")).isTrue();
  }
}
