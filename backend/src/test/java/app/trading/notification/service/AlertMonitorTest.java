package app.trading.notification.service;

import static org.assertj.core.api.Assertions.assertThat;

import app.trading.common.health.AlertCheck;
import app.trading.common.health.AlertProperties;
import app.trading.notification.api.MailApi;
import app.trading.support.MutableClock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 告警邮件的规则（E8，AC2-20）：异常时发告警、恢复时发恢复、同一项 30 分钟内不重复、没有收件人只记日志、检查本身出错不影响别的项。
 * 单元测试（邮件替身、可拨动的时钟）；邮件真的经过任务表和 SMTP 发出见 {@link AlertMailFlowTest}。
 */
class AlertMonitorTest {

  /** 记下发了哪些邮件："收件人 模板 变量" */
  static class Outbox implements MailApi {
    final List<String> sent = new ArrayList<>();

    @Override
    public void send(String to, String template, Map<String, String> params) {
      sent.add(to + " " + template + " " + params.get("itemZh") + (params.containsKey("detail") ? " " + params.get("detail") : ""));
    }
  }

  /** 状态可以改的检查项 */
  static class Switch implements AlertCheck {
    final String name;
    volatile boolean ok = true;

    Switch(String name) {
      this.name = name;
    }

    @Override
    public List<Item> evaluate() {
      return List.of(new Item(name, "项目" + name, "item " + name, ok, ok ? "正常" : name + " 坏了"));
    }
  }

  final MutableClock clock = new MutableClock();
  final Outbox outbox = new Outbox();

  static AlertProperties props(String... emails) {
    AlertProperties d = AlertProperties.defaults();
    return new AlertProperties(true, List.of(emails), d.throttle(), d.marketSilence(), d.scanStall(), d.nodeFailures(), d.mailFailures());
  }

  @Test
  void 异常时发一次告警_持续异常不重复_恢复时发恢复邮件_每个收件人一封() {
    Switch market = new Switch("market");
    AlertMonitor m = new AlertMonitor(List.of(market), props("ops@example.com", " ", "cto@example.com"), outbox, clock);
    m.check();
    assertThat(outbox.sent).as("正常时不发").isEmpty();
    market.ok = false;
    m.check();
    assertThat(outbox.sent).containsExactly("ops@example.com OPS_ALERT 项目market market 坏了", "cto@example.com OPS_ALERT 项目market market 坏了");
    clock.advance(Duration.ofMinutes(45));
    m.check();
    assertThat(outbox.sent).as("一直异常：这次异常已经发过，不再发").hasSize(2);
    market.ok = true;
    m.check();
    assertThat(outbox.sent).hasSize(4).endsWith("cto@example.com OPS_RECOVERED 项目market");
    m.check();
    assertThat(outbox.sent).as("恢复只发一次").hasSize(4);
  }

  @Test
  void 同一项30分钟内反复断开不重复发_过了30分钟还在异常再发一封() {
    Switch node = new Switch("node.TRC20");
    AlertMonitor m = new AlertMonitor(List.of(node), props("ops@example.com"), outbox, clock);
    node.ok = false;
    m.check();
    node.ok = true;
    clock.advance(Duration.ofMinutes(1));
    m.check();
    assertThat(outbox.sent).extracting(s -> s.split(" ")[1]).containsExactly("OPS_ALERT", "OPS_RECOVERED");
    // 5 分钟后又断：距离上一封告警不到 30 分钟，不发；恢复时也不发恢复（这次没发告警）
    clock.advance(Duration.ofMinutes(4));
    node.ok = false;
    m.check();
    assertThat(outbox.sent).hasSize(2);
    clock.advance(Duration.ofMinutes(10));
    node.ok = true;
    m.check();
    assertThat(outbox.sent).as("这次没发告警，也不发恢复").hasSize(2);
    // 再断，并且一直持续到距离上一封告警满 30 分钟：发
    node.ok = false;
    m.check();
    assertThat(outbox.sent).hasSize(2);
    clock.advance(Duration.ofMinutes(15));
    m.check();
    assertThat(outbox.sent).hasSize(3).last().asString().startsWith("ops@example.com OPS_ALERT");
  }

  @Test
  void 每一项分别节流_检查本身出错不影响别的项() {
    Switch market = new Switch("market");
    Switch mail = new Switch("mail");
    AlertCheck broken = () -> {
      throw new IllegalStateException("检查出错");
    };
    AlertMonitor m = new AlertMonitor(List.of(broken, market, mail), props("ops@example.com"), outbox, clock);
    market.ok = false;
    m.check();
    mail.ok = false;
    m.check();
    assertThat(outbox.sent).extracting(s -> s.split(" ")[2]).containsExactly("项目market", "项目mail");
  }

  @Test
  void 没有配置告警邮箱时只记日志() {
    Switch market = new Switch("market");
    AlertMonitor m = new AlertMonitor(List.of(market), props(), outbox, clock);
    market.ok = false;
    m.check();
    market.ok = true;
    m.check();
    assertThat(outbox.sent).isEmpty();
  }

  @Test
  void 关闭时定时任务不运行() {
    Switch market = new Switch("market");
    AlertProperties d = AlertProperties.defaults();
    AlertProperties off = new AlertProperties(false, List.of("ops@example.com"), d.throttle(), d.marketSilence(), d.scanStall(), d.nodeFailures(), d.mailFailures());
    market.ok = false;
    new AlertMonitor(List.of(market), off, outbox, clock).tick();
    assertThat(outbox.sent).isEmpty();
    new AlertMonitor(List.of(market), props("ops@example.com"), outbox, clock).tick();
    assertThat(outbox.sent).hasSize(1);
  }

  @Test
  void 邮件连续5封发送失败告警_成功一封恢复_没配邮件服务器不检查() {
    MailHealth h = new MailHealth(AlertProperties.defaults(), true);
    for (int i = 0; i < 4; i++) h.failed("MailConnectException: Couldn't connect to host");
    assertThat(h.evaluate()).singleElement().matches(AlertCheck.Item::ok);
    h.failed("MailConnectException: Couldn't connect to host");
    AlertCheck.Item down = h.evaluate().getFirst();
    assertThat(down.ok()).isFalse();
    assertThat(down.name()).isEqualTo("mail");
    assertThat(down.detail()).contains("连续 5 封");
    h.succeeded();
    assertThat(h.evaluate().getFirst().ok()).isTrue();
    assertThat(new MailHealth(AlertProperties.defaults(), false).evaluate()).isEmpty();
  }

  /** 可以"不再检查"的项（例如热钱包余额告警的下限改回 0） */
  static class Toggle extends Switch {
    volatile boolean enabled = true;

    Toggle(String name) {
      super(name);
    }

    @Override
    public List<Item> evaluate() {
      return enabled ? super.evaluate() : List.of();
    }
  }

  @Test
  void 不再检查的项_清掉状态不发恢复邮件_重新启用后按新的一次异常处理() {
    Toggle hot = new Toggle("hot.ERC20.usdt");
    AlertMonitor m = new AlertMonitor(List.of(hot), props("ops@example.com"), outbox, clock);
    hot.ok = false;
    m.check();
    assertThat(outbox.sent).containsExactly("ops@example.com OPS_ALERT 项目hot.ERC20.usdt hot.ERC20.usdt 坏了");
    hot.enabled = false;
    m.check();
    assertThat(outbox.sent).as("下限改回 0：不发\"已恢复\"").hasSize(1);
    clock.advance(Duration.ofMinutes(31));
    hot.enabled = true;
    m.check();
    assertThat(outbox.sent).as("重新启用、仍然低：过了节流期再发一封告警").hasSize(2);
    hot.ok = true;
    m.check();
    assertThat(outbox.sent).last().asString().contains("OPS_RECOVERED");
  }

  @Test
  void 有检查出错的一轮不清别的项的状态() {
    Toggle hot = new Toggle("hot.BSC.gas");
    AlertCheck bad = () -> {
      throw new IllegalStateException("坏了");
    };
    java.util.concurrent.atomic.AtomicBoolean fail = new java.util.concurrent.atomic.AtomicBoolean(false);
    AlertCheck flaky = () -> {
      if (fail.get()) return bad.evaluate();
      return List.of();
    };
    AlertMonitor m = new AlertMonitor(List.of(flaky, hot), props("ops@example.com"), outbox, clock);
    hot.ok = false;
    m.check();
    fail.set(true);
    hot.enabled = false;
    m.check();
    fail.set(false);
    hot.enabled = true;
    m.check();
    assertThat(outbox.sent).as("状态没被清：持续异常不重复发").hasSize(1);
  }

  /**
   * 生产方案 v1 07 页 R-5（审查 #26 🟡）：钱包提供方余额低于下限 → 告警；中间查不到余额（刚启动、切换提供方）时告警项不能消失
   * （消失时只清状态、不发恢复邮件）；余额回到下限以上要收到"已恢复"。用真的 PaymentHotWallet（包内可见，反射建），余额和配置用替身
   */
  @Test
  void 余额告警_低于下限_中间查不到余额_恢复时照样发恢复邮件_R5() throws Exception {
    var payments = org.mockito.Mockito.mock(app.trading.payment.api.PaymentApi.class);
    var config = org.mockito.Mockito.mock(app.trading.common.config.SystemConfig.class);
    org.mockito.Mockito.when(config.decimal(org.mockito.ArgumentMatchers.eq(app.trading.common.config.ConfigKey.PAYMENT_BALANCE_MIN_USDT), org.mockito.ArgumentMatchers.any()))
        .thenReturn(new java.math.BigDecimal("5000"));
    var ctor = Class.forName("app.trading.wallet.payment.PaymentHotWallet").getDeclaredConstructor(app.trading.payment.api.PaymentApi.class,
        app.trading.common.config.SystemConfig.class);
    ctor.setAccessible(true);
    AlertCheck hot = (AlertCheck) ctor.newInstance(payments, config);
    AlertMonitor m = new AlertMonitor(List.of(hot), props("ops@example.com"), outbox, clock);
    java.util.function.Consumer<String> balance = v -> org.mockito.Mockito.when(payments.balance())
        .thenReturn(new app.trading.payment.api.PaymentApi.Balance("TOPUP", v == null ? null : new java.math.BigDecimal(v), null, null));

    balance.accept(null);
    m.check();
    assertThat(outbox.sent).as("从来没查到过余额：不检查").isEmpty();
    balance.accept("4000");
    m.check();
    assertThat(outbox.sent).singleElement().asString().startsWith("ops@example.com OPS_ALERT 钱包提供方可用余额低于告警下限");
    balance.accept(null);
    clock.advance(Duration.ofMinutes(1));
    m.check();
    assertThat(hot.evaluate()).singleElement().satisfies(i -> assertThat(i.ok()).as("查不到余额：沿用上一次的判断（低）").isFalse());
    balance.accept("6000");
    m.check();
    assertThat(outbox.sent).hasSize(2).last().asString().isEqualTo("ops@example.com OPS_RECOVERED 钱包提供方可用余额低于告警下限");
  }
  /** 一项列出多个品种（11/30 以前报价服务的 quote.guard-hold）：说明里列着哪些品种可以变 */
  static class Aggregate implements AlertCheck {
    final java.util.Set<String> held = new java.util.TreeSet<>();

    @Override
    public List<Item> evaluate() {
      return List.of(new Item("quote.guard-hold", "报价等确认", "Quote held", held.isEmpty(), held.isEmpty() ? "正常" : String.join(",", held)));
    }
  }

  /**
   * 11/30 测试环境复现（问题 2）：一项列出多个品种时，这一项已经异常后再加进来的品种不发邮件；一部分品种恢复时也不发恢复邮件。
   * 这是 AlertMonitor 的设计（按项的状态变化发），这里记下来；报价服务因此改成每个品种单独一项（下一个测试）
   */
  @Test
  void 一项列多个品种_已经异常后加进来的品种不发邮件_一部分恢复也不发恢复_记下现状() {
    Aggregate agg = new Aggregate();
    AlertMonitor m = new AlertMonitor(List.of(agg), props("ops@example.com"), outbox, clock);
    agg.held.addAll(List.of("AUDJPY", "EURAUD", "EURGBP", "EURJPY", "GBPUSD", "USDCHF"));
    m.check();
    assertThat(outbox.sent).singleElement().asString().endsWith("AUDJPY,EURAUD,EURGBP,EURJPY,GBPUSD,USDCHF");
    clock.advance(Duration.ofSeconds(10));
    agg.held.addAll(List.of("AUDCAD", "AUDNZD", "AUDUSD", "EURCAD", "EURCHF", "GBPAUD", "NZDUSD", "USDJPY"));
    m.check();
    assertThat(outbox.sent).as("又进来 8 个：只改了说明，不发").hasSize(1);
    clock.advance(Duration.ofMinutes(45));
    agg.held.removeAll(List.of("AUDJPY", "EURAUD", "EURGBP", "EURJPY", "GBPUSD", "USDCHF"));
    m.check();
    assertThat(outbox.sent).as("最早的 6 个确认恢复了、还剩 8 个：不发恢复，也不再告警（这次异常已经发过）").hasSize(1);
    clock.advance(Duration.ofHours(3));
    m.check();
    assertThat(outbox.sent).as("几个小时一直这样，没有新邮件").hasSize(1);
  }

  /** 每个品种单独一项（11/30 起报价服务的 quote.guard-hold.<品种>）；恢复后这一项还在（ok=true），不会消失 */
  static class PerSymbol implements AlertCheck {
    final java.util.Set<String> held = new java.util.TreeSet<>();
    final java.util.Set<String> listed = new java.util.TreeSet<>();

    @Override
    public List<Item> evaluate() {
      listed.addAll(held);
      return listed.stream().map(sym -> new Item("quote.guard-hold." + sym, "等确认：" + sym, "held " + sym, !held.contains(sym), sym)).toList();
    }
  }

  @Test
  void 每个品种单独一项_后进来的品种各自发告警_每个品种恢复各自发恢复() {
    PerSymbol per = new PerSymbol();
    AlertMonitor m = new AlertMonitor(List.of(per), props("ops@example.com"), outbox, clock);
    per.held.addAll(List.of("GBPUSD", "USDCHF"));
    m.check();
    assertThat(outbox.sent).hasSize(2);
    clock.advance(Duration.ofSeconds(10));
    per.held.add("USDJPY");
    m.check();
    assertThat(outbox.sent).as("后进来的品种也发").hasSize(3).last().asString().isEqualTo("ops@example.com OPS_ALERT 等确认：USDJPY USDJPY");
    clock.advance(Duration.ofMinutes(45));
    per.held.remove("GBPUSD");
    m.check();
    assertThat(outbox.sent).as("一个恢复：发它的恢复，别的还在等").hasSize(4).last().asString().isEqualTo("ops@example.com OPS_RECOVERED 等确认：GBPUSD");
    per.held.clear();
    m.check();
    assertThat(outbox.sent).hasSize(6).filteredOn(x -> x.contains("OPS_RECOVERED")).hasSize(3);
  }
}
