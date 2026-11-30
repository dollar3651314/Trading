package app.quote.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.Test;

/**
 * 11/30（交易端 V48，Amos 选 B）：交易时段按品种的时区解释，跟着夏令时走。夏令时切换日：美国 2026-11-01 回到冬令时、2027-03-14 进入夏令时；
 * 澳洲 2027-04-04 回到冬令时、2026-10-04 进入夏令时；香港没有夏令时。
 */
class SessionTimeZoneTest {

  final SymbolCatalog c = TestCatalogs.v48();

  boolean open(String sym, String utc) {
    return c.isOpen(sym, Instant.parse(utc));
  }

  @Test
  void 美股按纽约时间0930到1600_冬天是UTC1430_夏天是UTC1330() {
    // 冬令时（2026-11-02 周一，切换后第一天）
    assertThat(open("AAPL", "2026-11-02T14:29:00Z")).as("冬天 UTC 14:29 = 纽约 09:29，盘前").isFalse();
    assertThat(open("AAPL", "2026-11-02T14:30:00Z")).isTrue();
    assertThat(open("AAPL", "2026-11-02T20:59:00Z")).isTrue();
    assertThat(open("AAPL", "2026-11-02T21:00:00Z")).isFalse();
    // 夏令时（2026-10-30 周五，切换前）
    assertThat(open("AAPL", "2026-10-30T13:30:00Z")).isTrue();
    assertThat(open("AAPL", "2026-10-30T19:59:00Z")).isTrue();
    assertThat(open("AAPL", "2026-10-30T20:00:00Z")).isFalse();
    // 2027-03-14 进入夏令时（周日）：之前的周五按冬天、之后的周一按夏天
    assertThat(open("AAPL", "2027-03-12T13:30:00Z")).as("周五还是冬天，UTC 13:30 = 纽约 08:30").isFalse();
    assertThat(open("AAPL", "2027-03-12T14:30:00Z")).isTrue();
    assertThat(open("AAPL", "2027-03-15T13:29:00Z")).isFalse();
    assertThat(open("AAPL", "2027-03-15T13:30:00Z")).as("周一已是夏天").isTrue();
    assertThat(open("AAPL", "2027-03-14T15:00:00Z")).as("周日不开").isFalse();
  }

  @Test
  void 指数和原油_纽约时间每天1700到1800休市_周日1800开_切换日当天也对() {
    // 冬天：休市 UTC 22:00～23:00
    assertThat(open("US30", "2026-11-02T21:59:00Z")).isTrue();
    assertThat(open("US30", "2026-11-02T22:00:00Z")).isFalse();
    assertThat(open("US30", "2026-11-02T22:59:00Z")).isFalse();
    assertThat(open("US30", "2026-11-02T23:00:00Z")).isTrue();
    // 夏天：休市 UTC 21:00～22:00
    assertThat(open("XTIUSD", "2027-03-15T20:59:00Z")).isTrue();
    assertThat(open("XTIUSD", "2027-03-15T21:00:00Z")).isFalse();
    assertThat(open("XTIUSD", "2027-03-15T22:00:00Z")).isTrue();
    // 切换日（周日）的开盘：2026-11-01 已是冬天 → UTC 23:00；2027-03-14 已是夏天 → UTC 22:00
    assertThat(open("US30", "2026-11-01T22:30:00Z")).isFalse();
    assertThat(open("US30", "2026-11-01T23:00:00Z")).isTrue();
    assertThat(open("US30", "2027-03-14T21:59:00Z")).isFalse();
    assertThat(open("US30", "2027-03-14T22:00:00Z")).isTrue();
    // 周五 16:00 收：冬天 UTC 21:00、夏天 UTC 20:00
    assertThat(open("US30", "2026-11-06T20:59:00Z")).isTrue();
    assertThat(open("US30", "2026-11-06T21:00:00Z")).isFalse();
    assertThat(open("US30", "2027-03-19T19:59:00Z")).isTrue();
    assertThat(open("US30", "2027-03-19T20:00:00Z")).isFalse();
  }

  @Test
  void HK50按香港时间_本地三段休市全年一样_跟着纽约的每天休市在香港0500到0700之间() {
    // 08:45～09:15、12:30～13:00、16:30～17:15 HKT = UTC 00:45～01:15、04:30～05:00、08:30～09:15（香港没有夏令时，全年一样）
    for (String day : new String[] {"2026-11-03", "2027-03-16", "2027-07-06"}) {
      assertThat(open("HK50", day + "T00:44:00Z")).as(day).isTrue();
      assertThat(open("HK50", day + "T00:45:00Z")).as(day).isFalse();
      assertThat(open("HK50", day + "T01:15:00Z")).as(day).isTrue();
      assertThat(open("HK50", day + "T04:30:00Z")).as(day).isFalse();
      assertThat(open("HK50", day + "T05:00:00Z")).as(day).isTrue();
      assertThat(open("HK50", day + "T08:30:00Z")).as(day).isFalse();
      assertThat(open("HK50", day + "T09:15:00Z")).as(day).isTrue();
      // 跟着纽约的每天休市：香港 05:00～07:00 = UTC 21:00～23:00（前一天）
      assertThat(open("HK50", day + "T21:00:00Z")).as(day).isFalse();
      assertThat(open("HK50", day + "T22:59:00Z")).as(day).isFalse();
      assertThat(open("HK50", day + "T23:00:00Z")).as(day).isTrue();
    }
  }

  @Test
  void AUS200按悉尼时间_本地1630到1710休市跟着悉尼夏令时走() {
    // 悉尼夏令时（AEDT，UTC+11）：16:30～17:10 = UTC 05:30～06:10
    assertThat(open("AUS200", "2026-11-03T05:29:00Z")).isTrue();
    assertThat(open("AUS200", "2026-11-03T05:30:00Z")).isFalse();
    assertThat(open("AUS200", "2026-11-03T06:10:00Z")).isTrue();
    // 悉尼冬令时（AEST，UTC+10，2027-04-04 起）：= UTC 06:30～07:10
    assertThat(open("AUS200", "2027-04-06T06:29:00Z")).isTrue();
    assertThat(open("AUS200", "2027-04-06T06:30:00Z")).isFalse();
    assertThat(open("AUS200", "2027-04-06T07:10:00Z")).isTrue();
  }

  @Test
  void 外汇没改_仍是UTC周日2200到周五2100() {
    assertThat(open("EURUSD", "2026-11-01T21:59:00Z")).isFalse();
    assertThat(open("EURUSD", "2026-11-01T22:00:00Z")).isTrue();
    assertThat(open("EURUSD", "2027-03-14T22:00:00Z")).isTrue();
    assertThat(open("EURUSD", "2026-11-06T20:59:00Z")).isTrue();
    assertThat(open("EURUSD", "2026-11-06T21:00:00Z")).isFalse();
  }

  @Test
  void 黄金白银_纽约时间每天1700到1800休市_每周开收盘冬天UTC和以前一样() {
    // 冬天：周日 UTC 22:00 开（和以前一样）、每天 UTC 22:00～23:00 休市、周五 UTC 21:00 收（和以前一样）
    assertThat(open("XAUUSD", "2026-11-01T21:59:00Z")).isFalse();
    assertThat(open("XAUUSD", "2026-11-01T22:00:00Z")).as("切换日周日：纽约 17:00 = 冬天 UTC 22:00").isTrue();
    assertThat(open("XAUUSD", "2026-11-02T21:59:00Z")).isTrue();
    assertThat(open("XAUUSD", "2026-11-02T22:00:00Z")).isFalse();
    assertThat(open("XAUUSD", "2026-11-02T23:00:00Z")).isTrue();
    assertThat(open("XAUUSD", "2026-11-06T20:59:00Z")).isTrue();
    assertThat(open("XAUUSD", "2026-11-06T21:00:00Z")).isFalse();
    // 夏天整体早一小时
    assertThat(open("XAUUSD", "2027-03-14T21:00:00Z")).as("切换日周日：纽约 17:00 = 夏天 UTC 21:00").isTrue();
    assertThat(open("XAUUSD", "2027-03-15T21:00:00Z")).isFalse();
    assertThat(open("XAUUSD", "2027-03-15T22:00:00Z")).isTrue();
    assertThat(open("XAUUSD", "2027-03-19T19:59:00Z")).isTrue();
    assertThat(open("XAUUSD", "2027-03-19T20:00:00Z")).isFalse();
  }
}
