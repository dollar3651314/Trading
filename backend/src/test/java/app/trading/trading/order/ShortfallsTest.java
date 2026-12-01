package app.trading.trading.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import app.trading.common.config.ConfigKey;
import app.trading.common.config.SystemConfig;
import app.trading.risk.api.RiskApi;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** 穿仓金额（12/01 按金额，V54）：计算、当日合计达到告警线时一天只发一封邮件、自动暂停的开关和阈值。 */
class ShortfallsTest {

  OrderMapper mapper = mock(OrderMapper.class);
  RiskApi risk = mock(RiskApi.class);
  SystemConfig config = mock(SystemConfig.class);
  MutableClock clock = new MutableClock(Instant.parse("2026-12-01T10:00:00Z"));
  Shortfalls s;

  static final class MutableClock extends Clock {
    Instant now;

    MutableClock(Instant now) {
      this.now = now;
    }

    @Override
    public java.time.ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  @BeforeEach
  void setUp() {
    s = new Shortfalls(mapper, risk, config, clock);
    when(config.decimal(eq(ConfigKey.RISK_SHORTFALL_ALERT_USD), any())).thenReturn(new BigDecimal("1000"));
    when(config.text(eq(ConfigKey.RISK_AMOUNT_AUTO_PAUSE), any())).thenReturn("false");
    when(config.decimal(eq(ConfigKey.RISK_AMOUNT_PAUSE_SHORTFALL_USD), any())).thenReturn(new BigDecimal("5000"));
    // "今天发过"存在配置里（库），这里用一个变量代替
    when(config.text(eq(ConfigKey.RISK_SHORTFALL_ALERTED_DAY), any())).thenAnswer(inv -> alerted[0]);
    org.mockito.Mockito.doAnswer(inv -> {
      alerted[0] = inv.getArgument(1);
      return null;
    }).when(config).setBySystem(eq(ConfigKey.RISK_SHORTFALL_ALERTED_DAY), any(), any());
  }

  final String[] alerted = {""};

  PositionRow pos() {
    PositionRow p = new PositionRow();
    p.publicNo = 77L;
    p.userId = 5;
    p.symbol = "XAUUSD";
    return p;
  }

  @Test
  void 穿仓金额_亏损超过保证金的部分_没超过为空() {
    assertThat(Shortfalls.of(new BigDecimal("-649.77"), new BigDecimal("100"))).isEqualByComparingTo("549.77");
    assertThat(Shortfalls.of(new BigDecimal("-100"), new BigDecimal("100"))).as("正好亏光不算穿仓").isNull();
    assertThat(Shortfalls.of(new BigDecimal("-99.99"), new BigDecimal("100"))).isNull();
    assertThat(Shortfalls.of(new BigDecimal("50"), new BigDecimal("100"))).isNull();
    assertThat(Shortfalls.of(new BigDecimal("-100.000000001"), new BigDecimal("100"))).as("8 位小数四舍五入后是 0 的不算").isNull();
  }

  @Test
  void 告警_当日合计达到告警线才发_一天只发一封_重启后不重发_第二天重新算() {
    when(mapper.shortfallSince(any(), isNull(), eq(false))).thenReturn(new BigDecimal("999.99"));
    s.recorded(pos(), new BigDecimal("10"));
    verify(risk, never()).notifyStaff(any(), anyMap());

    when(mapper.shortfallSince(any(), isNull(), eq(false))).thenReturn(new BigDecimal("1000.00"));
    s.recorded(pos(), new BigDecimal("0.01"));
    @SuppressWarnings("unchecked")
    ArgumentCaptor<Map<String, String>> params = ArgumentCaptor.forClass(Map.class);
    verify(risk, times(1)).notifyStaff(eq(Shortfalls.TEMPLATE), params.capture());
    assertThat(params.getValue()).containsEntry("total", "1000.00").containsEntry("threshold", "1000.00").containsEntry("symbol", "XAUUSD")
        .containsEntry("positionNo", "77").containsEntry("amount", "0.01");
    assertThat(alerted[0]).isEqualTo("2026-12-01");

    // 同一天再穿仓：不再发；应用重启（新的实例）也不再发
    when(mapper.shortfallSince(any(), isNull(), eq(false))).thenReturn(new BigDecimal("3000"));
    s.recorded(pos(), new BigDecimal("2000"));
    new Shortfalls(mapper, risk, config, clock).recorded(pos(), new BigDecimal("1"));
    verify(risk, times(1)).notifyStaff(any(), anyMap());

    // 第二天（UTC）：从 0 点起重新算
    clock.now = Instant.parse("2026-12-02T00:00:01Z");
    when(mapper.shortfallSince(eq(java.time.LocalDateTime.parse("2026-12-02T00:00")), isNull(), eq(false))).thenReturn(new BigDecimal("1500"));
    s.recorded(pos(), new BigDecimal("1500"));
    verify(risk, times(2)).notifyStaff(any(), anyMap());
  }

  @Test
  void 平仓事务里只登记_提交以后才判断和发_发邮件出错不抛出_不影响平仓_下一笔再试() {
    when(mapper.shortfallSince(any(), isNull(), eq(false))).thenReturn(new BigDecimal("5000"));
    org.mockito.Mockito.doThrow(new RuntimeException("邮件任务写不进去")).when(risk).notifyStaff(any(), anyMap());
    org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
    try {
      s.recorded(pos(), new BigDecimal("10"));
      // 事务里：还没查、没发
      verify(mapper, never()).shortfallSince(any(), any(), org.mockito.ArgumentMatchers.anyBoolean());
      verify(risk, never()).notifyStaff(any(), anyMap());
      var syncs = org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations();
      assertThat(syncs).hasSize(1);
      // 提交以后：发邮件出错只记日志，不抛出
      syncs.getFirst().afterCommit();
    } finally {
      org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
    }
    verify(risk, times(1)).notifyStaff(any(), anyMap());
    assertThat(alerted[0]).as("没发出去不记日期，下一笔再试").isEmpty();
    org.mockito.Mockito.doNothing().when(risk).notifyStaff(any(), anyMap());
    s.recorded(pos(), new BigDecimal("1"));
    verify(risk, times(2)).notifyStaff(any(), anyMap());
    assertThat(alerted[0]).isEqualTo("2026-12-01");
  }

  @Test
  void 告警线0_不发也不查库() {
    when(config.decimal(eq(ConfigKey.RISK_SHORTFALL_ALERT_USD), any())).thenReturn(BigDecimal.ZERO);
    s.recorded(pos(), new BigDecimal("99999"));
    verify(mapper, never()).shortfallSince(any(), any(), org.mockito.ArgumentMatchers.anyBoolean());
    verify(risk, never()).notifyStaff(any(), anyMap());
  }

  @Test
  void 自动暂停_默认关_打开后按品种当日按金额持仓的穿仓和阈值比_阈值0不暂停() {
    when(mapper.shortfallSince(any(), eq("XAUUSD"), eq(true))).thenReturn(new BigDecimal("5000"));
    assertThat(s.amountPaused("XAUUSD")).as("开关关着").isFalse();
    when(config.text(eq(ConfigKey.RISK_AMOUNT_AUTO_PAUSE), any())).thenReturn("true");
    assertThat(s.amountPaused("XAUUSD")).isTrue();
    when(mapper.shortfallSince(any(), eq("XAUUSD"), eq(true))).thenReturn(new BigDecimal("4999.99"));
    assertThat(s.amountPaused("XAUUSD")).isFalse();
    when(mapper.shortfallSince(any(), eq("XAUUSD"), eq(true))).thenReturn(new BigDecimal("1000000"));
    when(config.decimal(eq(ConfigKey.RISK_AMOUNT_PAUSE_SHORTFALL_USD), any())).thenReturn(BigDecimal.ZERO);
    assertThat(s.amountPaused("XAUUSD")).as("阈值 0 = 不暂停").isFalse();
  }
}
