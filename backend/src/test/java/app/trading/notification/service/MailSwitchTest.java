package app.trading.notification.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import app.trading.common.config.ConfigKey;
import app.trading.common.config.SystemConfig;
import app.trading.notification.api.MailApi;
import app.trading.notification.api.NotifyChannel;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 12/02 邮件发送开关（系统配置 mail.mode，Amos 选 1A 2A）：ALL 全部发送 / ALERTS_ONLY 只发告警（STAFF 模板）/ NONE 全部不发。
 * 不发的写通知记录 SKIPPED（原因"邮件开关：…"），不排邮件任务；站内信、推送、Telegram 不受影响。库里没有这一行时用环境默认（测试 profile 是 ALL）。
 */
class MailSwitchTest extends NotifyTestSupport {

  @Autowired SystemConfig config;
  @Autowired MailApi mail;

  @AfterEach
  void reset() {
    jdbc.update("DELETE FROM common_config WHERE config_key = ?", ConfigKey.MAIL_MODE.key);
    config.refresh();
  }

  void mode(String m) {
    config.setBySystem(ConfigKey.MAIL_MODE, m, LocalDateTime.now());
  }

  long mailTasks() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM common_task WHERE task_type = ?", Long.class, NotifyService.MAIL_TASK);
  }

  /** 按邮箱发的记录："状态 原因" */
  String addressRecord(String to, String template) {
    return jdbc.queryForObject("SELECT CONCAT(status, ' ', COALESCE(error, '-')) FROM notify_record WHERE recipient = ? AND template_code = ? ORDER BY id DESC LIMIT 1",
        String.class, to, template);
  }

  @Test
  void 默认全部发送_库里没有这一行时用环境默认() throws Exception {
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM common_config WHERE config_key = 'mail.mode'", Integer.class)).as("迁移不写这一行").isZero();
    assertThat(admin.mailModeNow()).isEqualTo("ALL");
    User u = registerClean();
    long before = mailTasks();
    notify.toUser(u.id(), "DEPOSIT_CREDITED", Map.of("amount", "1", "chain", "BSC"));
    assertThat(records(u.id())).contains("EMAIL PENDING -");
    assertThat(mailTasks()).isEqualTo(before + 1);
  }

  @Test
  void 只发告警_STAFF告警照发_客户模板_后台手动_验证码都不发_记SKIPPED_站内信照常() throws Exception {
    User u = registerClean();
    mode("ALERTS_ONLY");
    long before = mailTasks();
    String ops = "ops" + System.nanoTime() + "@example.com";
    mail.send(ops, "OPS_ALERT", Map.of("title", "测试", "detail", "x", "since", "-", "name", "t"));
    assertThat(addressRecord(ops, "OPS_ALERT")).isEqualTo("PENDING -");
    assertThat(mailTasks()).as("告警排了任务").isEqualTo(before + 1);

    notify.toUser(u.id(), "DEPOSIT_CREDITED", Map.of("amount", "1", "chain", "BSC"));
    admin.manual(u.id(), Set.of(NotifyChannel.EMAIL, NotifyChannel.INBOX), "标题", "正文", 9);
    String code = "c" + System.nanoTime() + "@example.com";
    mail.send(code, "EMAIL_CODE", Map.of("code", "123456", "purpose", "REGISTER"));
    assertThat(mailTasks()).as("其余都没排任务").isEqualTo(before + 1);
    assertThat(records(u.id())).contains("EMAIL SKIPPED 邮件开关：只发告警").contains("INBOX SENT -").doesNotContain("EMAIL PENDING -");
    assertThat(jdbc.queryForList("SELECT source FROM notify_record WHERE user_id = ? AND channel = 'EMAIL'", String.class, u.id())).containsExactlyInAnyOrder("TEMPLATE",
        "MANUAL");
    assertThat(addressRecord(code, "EMAIL_CODE")).isEqualTo("SKIPPED 邮件开关：只发告警");
  }

  @Test
  void 全部不发_告警也不发_记SKIPPED_站内信照常() throws Exception {
    User u = registerClean();
    mode("NONE");
    long before = mailTasks();
    String ops = "ops" + System.nanoTime() + "@example.com";
    mail.send(ops, "OPS_ALERT", Map.of("title", "测试", "detail", "x", "since", "-", "name", "t"));
    notify.toUser(u.id(), "DEPOSIT_CREDITED", Map.of("amount", "1", "chain", "BSC"));
    admin.manual(u.id(), Set.of(NotifyChannel.EMAIL), "标题", "正文", 9);
    assertThat(mailTasks()).isEqualTo(before);
    assertThat(addressRecord(ops, "OPS_ALERT")).isEqualTo("SKIPPED 邮件开关：全部不发");
    assertThat(records(u.id())).contains("EMAIL SKIPPED 邮件开关：全部不发").contains("INBOX SENT -").doesNotContain("EMAIL PENDING -");
    // 后台通知记录按 SKIPPED 能筛出来
    assertThat(admin.records(NotifyChannel.EMAIL, "SKIPPED", List.of(u.id()), 0, 20).total()).isEqualTo(2);
  }

  @Test
  void 全部发送_三种都排任务() throws Exception {
    User u = registerClean();
    mode("ALL");
    long before = mailTasks();
    mail.send("ops" + System.nanoTime() + "@example.com", "OPS_ALERT", Map.of("title", "测试", "detail", "x", "since", "-", "name", "t"));
    notify.toUser(u.id(), "DEPOSIT_CREDITED", Map.of("amount", "1", "chain", "BSC"));
    admin.manual(u.id(), Set.of(NotifyChannel.EMAIL), "标题", "正文", 9);
    assertThat(mailTasks()).isEqualTo(before + 3);
  }

  @Test
  void 环境默认_库里的值优先_认不出来的值按ALL() {
    SystemConfig cfg = mock(SystemConfig.class);
    NotifyProperties none = new NotifyProperties(false, new NotifyProperties.Mail(null, 587, null, null, null, "STARTTLS"),
        new NotifyProperties.Push(null, null, null, java.time.Duration.ofHours(24), List.of(), false, 10), java.time.Duration.ofMinutes(30), "NONE");
    NotifyService s = new NotifyService(null, null, null, null, null, null, none, null, null, cfg);
    when(cfg.text(eq(ConfigKey.MAIL_MODE), any())).thenReturn(null);
    assertThat(s.mailMode()).as("测试环境 compose 默认 NONE").isEqualTo("NONE");
    assertThat(s.mailBlocked(true)).isEqualTo(NotifyService.SKIP_MAIL_NONE);
    when(cfg.text(eq(ConfigKey.MAIL_MODE), any())).thenReturn("alerts_only");
    assertThat(s.mailMode()).as("后台改过的值优先").isEqualTo("ALERTS_ONLY");
    assertThat(s.mailBlocked(true)).isNull();
    assertThat(s.mailBlocked(false)).isEqualTo(NotifyService.SKIP_MAIL_ALERTS_ONLY);
    when(cfg.text(eq(ConfigKey.MAIL_MODE), any())).thenReturn("whatever");
    assertThat(s.mailMode()).as("库里的值认不出来：用环境默认").isEqualTo("NONE");
    NotifyProperties bad = new NotifyProperties(false, none.mail(), none.push(), java.time.Duration.ofMinutes(30), "??");
    when(cfg.text(eq(ConfigKey.MAIL_MODE), any())).thenReturn(null);
    assertThat(new NotifyService(null, null, null, null, null, null, bad, null, null, cfg).mailMode()).isEqualTo("ALL");
  }
}
