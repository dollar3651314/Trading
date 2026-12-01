package app.trading.notification.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import app.trading.account.api.AccountApi;
import app.trading.common.health.AlertProperties;
import app.trading.common.task.Task;
import app.trading.common.task.TaskService;
import app.trading.common.task.TaskStatus;
import app.trading.notification.api.TelegramSender;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import tools.jackson.databind.ObjectMapper;

/**
 * 通知任务里和 Telegram、纯 TG 客户有关的部分（不启动 Spring）：TG 提醒按客户语言生成、按分类定优先级、「查看」直达页面，
 * 发出后回调才记"已发送"；邮件任务遇到没有邮箱的客户记"跳过"、不算邮件服务故障（技术方案 07 页第 2b 节）。
 */
class TelegramWorkerTest {

  record Sent(long userId, String text, TelegramSender.Priority priority, String viewPath, List<TelegramSender.Action> actions, Consumer<String> done) {}

  final ObjectMapper json = new ObjectMapper();
  final TaskService tasks = mock(TaskService.class);
  final NotifyMapper mapper = mock(NotifyMapper.class);
  final AccountApi accounts = mock(AccountApi.class);
  final List<Sent> sent = new ArrayList<>();
  final List<String> mails = new ArrayList<>();
  final MailHealth mailHealth = new MailHealth(AlertProperties.defaults(), true);
  /** 12/01：每次发送的 Delivery（新设备提醒静默、记消息编号） */
  final List<TelegramSender.Delivery> deliveries = new ArrayList<>();
  final TelegramSender sender = new TelegramSender() {
    @Override
    public Result send(long userId, String text, Priority priority, String viewPath, List<Action> actions, Consumer<String> done) {
      sent.add(new Sent(userId, text, priority, viewPath, actions, done));
      return TelegramSender.Result.QUEUED;
    }

    @Override
    public Result send(long userId, String text, Priority priority, String viewPath, List<Action> actions, Delivery delivery, Consumer<String> done) {
      deliveries.add(delivery);
      return send(userId, text, priority, viewPath, actions, done);
    }
  };

  TelegramWorkerTest() {
    Rows.TemplateRow margin = new Rows.TemplateRow();
    margin.code = "MARGIN_CALL";
    margin.titleZh = "保证金预警";
    margin.titleEn = "Margin call";
    margin.bodyZh = "保证金水平 {level}%";
    margin.bodyEn = "Margin level {level}%";
    when(mapper.template("MARGIN_CALL")).thenReturn(margin);
    Rows.TemplateRow login = new Rows.TemplateRow();
    login.code = "LOGIN_NEW_DEVICE";
    // 12/01 起是"新设备第一次打开网页"（V50 改了文案，按钮见 NotifyWorker.actions）
    login.titleZh = "新设备打开了网页";
    login.titleEn = "Web opened on a new device";
    login.bodyZh = "你的账户第一次在这台设备上打开了网页：{device}，IP {ip}，时间（UTC）{at}。";
    login.bodyEn = "Opened on a new device: {device}, IP {ip}, at {at}.";
    when(mapper.template("LOGIN_NEW_DEVICE")).thenReturn(login);
  }

  @Test
  void 新设备第一次打开网页_高优先级_带不是我冻结提现和退出所有网页会话按钮() {
    worker().handle(task(NotifyService.TG_TASK, Map.of("recordId", 7, "userId", 7, "template", "LOGIN_NEW_DEVICE",
        "params", Map.of("device", "iPhone · Safari", "ip", "203.0.113.*", "at", "2026-12-01 08:00"))));
    Sent s = sent.getFirst();
    assertThat(s.text()).isEqualTo("新设备打开了网页\n\n你的账户第一次在这台设备上打开了网页：iPhone · Safari，IP 203.0.113.*，时间（UTC）2026-12-01 08:00。");
    assertThat(s.priority()).isEqualTo(TelegramSender.Priority.HIGH);
    assertThat(s.actions()).containsExactly(new TelegramSender.Action("不是我，冻结提现", TelegramSender.ACTION_FREEZE),
        new TelegramSender.Action("退出所有网页会话", TelegramSender.ACTION_LOGOUT_ALL));
    // 12/01 Amos "A+B"：静默发送、记下消息编号（下次发主菜单时删掉）
    assertThat(deliveries).containsExactly(TelegramSender.Delivery.DEVICE_NOTICE);
  }

  NotifyWorker worker() {
    StaticListableBeanFactory f = new StaticListableBeanFactory(Map.of("tg", sender));
    return new NotifyWorker(tasks, mapper, (to, s, b) -> mails.add(to), accounts, json, mock(WebPush.class), "", mailHealth, f.getBeanProvider(TelegramSender.class));
  }

  Task task(String type, Map<String, Object> payload) {
    return new Task(9, type, json.writeValueAsString(payload), TaskStatus.RUNNING, 1, 5, null, null);
  }

  @Test
  void 强平预警高优先级_直达持仓_发出后才记已发送() {
    worker().handle(task(NotifyService.TG_TASK, Map.of("recordId", 5, "userId", 7, "template", "MARGIN_CALL", "params", Map.of("level", "80"))));
    assertThat(sent).hasSize(1);
    Sent s = sent.getFirst();
    assertThat(s.text()).isEqualTo("保证金预警\n\n保证金水平 80%");
    assertThat(s.priority()).isEqualTo(TelegramSender.Priority.HIGH);
    assertThat(s.viewPath()).isEqualTo("/positions");
    verify(tasks).succeed(9);
    verify(mapper, never()).updateRecord(anyLong(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any());
    s.done().accept(null);
    verify(mapper).updateRecord(5, "SENT", null);
  }

  @Test
  void 客户屏蔽了机器人_记失败原因() {
    worker().handle(task(NotifyService.TG_TASK, Map.of("recordId", 6, "userId", 7, "subject", "维护", "body", "今晚维护")));
    Sent s = sent.getFirst();
    assertThat(s.priority()).as("后台手动发的算系统消息，低优先级").isEqualTo(TelegramSender.Priority.LOW);
    assertThat(s.viewPath()).isNull();
    s.done().accept("Telegram 拒绝（403）");
    verify(mapper).updateRecord(6, "FAILED", "Telegram 拒绝（403）");
  }

  @Test
  void 邮件任务遇到没有邮箱的客户_记跳过_不算邮件故障() {
    when(accounts.email(7L)).thenReturn(Optional.empty());
    for (int i = 0; i < 10; i++) worker().handle(task(NotifyService.MAIL_TASK, Map.of("recordId", 8, "userId", 7, "subject", "s", "body", "b")));
    assertThat(mails).isEmpty();
    verify(mapper, org.mockito.Mockito.times(10)).updateRecord(8, "SKIPPED", NotifyService.SKIP_NO_EMAIL);
    assertThat(mailHealth.failures()).isZero();
    assertThat(mailHealth.evaluate().getFirst().ok()).isTrue();
  }
}
