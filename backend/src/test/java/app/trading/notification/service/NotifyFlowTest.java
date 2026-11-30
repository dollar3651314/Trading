package app.trading.notification.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import app.trading.account.api.AccountApi;
import app.trading.common.error.ValidationException;
import app.trading.common.task.TaskService;
import app.trading.common.task.TaskStatus;
import app.trading.notification.api.NotifyAdminApi;
import app.trading.notification.api.NotifyApi;
import app.trading.notification.api.NotifyChannel;
import app.trading.support.FixedClockConfig;
import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetup;
import jakarta.mail.internet.MimeMessage;
import jakarta.servlet.http.Cookie;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.ObjectMapper;

/**
 * 通知（S15a）：站内信、通知偏好、邮件、通知记录。邮件发到测试进程里的 SMTP 服务器（GreenMail，端口 3025），不连外网。
 */
/**
 * 通知（S15a）：站内信、通知偏好、邮件、通知记录。邮件发到测试进程里的 SMTP 服务器（GreenMail，端口 3025），不连外网。
 */
class NotifyFlowTest extends NotifyTestSupport {

  @Test
  void 验证码邮件按邮箱发_中英文各一份_记录已发送() throws Exception {
    User u = register();
    MimeMessage m = mailsTo(u.email()).getFirst();
    assertThat(m.getSubject()).isEqualTo("Trading 验证码 | Trading verification code");
    assertThat(body(m)).contains("您的验证码是").contains("Your code is").contains("10 分钟内有效");
    assertThat(m.getFrom()[0].toString()).isEqualTo("noreply@trading.test");
    assertThat(jdbc.queryForObject("SELECT status FROM notify_record WHERE recipient = ? AND template_code = 'EMAIL_CODE'", String.class, u.email())).isEqualTo("SENT");
  }

  @Test
  void 站内信按客户当前界面语言显示_未读数_标记已读_只能标记自己的() throws Exception {
    User u = registerClean();
    User other = registerClean();
    // V30（2026-10-21，体验建议第 11 条）：通过、驳回分成两个模板，通过的文案写明充值、交易、提现都已开通
    notify.toUser(u.id(), "KYC_REJECTED", Map.of("reason", "照片模糊"));
    notify.toUser(u.id(), "KYC_APPROVED", Map.of());

    String zh = call(get("/api/notifications?lang=zh-CN"), u.cookie(), null).getContentAsString();
    assertThat(zh).contains("\"total\":2").contains("\"kind\":\"kyc\"").contains("\"title\":\"身份认证已通过\"").contains("\"title\":\"身份认证未通过\"")
        .contains("您的身份认证已通过，充值、交易、提现均已开通。").contains("驳回原因：照片模糊").contains("\"read\":false")
        .doesNotContain("现在可以提现");
    assertThat(zh.indexOf("已通过")).as("最新的在前").isLessThan(zh.indexOf("未通过"));
    String en = call(get("/api/notifications?lang=en&page=1&pageSize=1"), u.cookie(), null).getContentAsString();
    assertThat(en).contains("\"total\":2").contains("\"pageSize\":1").contains("Deposits, trading and withdrawals are all available.")
        .doesNotContain("not approved");
    assertThat(call(get("/api/notifications/unread-count"), u.cookie(), null).getContentAsString()).isEqualTo("{\"count\":2}");

    // V46：站内信接口只认公开编号 N-xxxx；纯数字的内部 id 什么都不做
    long firstId = jdbc.queryForObject("SELECT MIN(id) FROM notify_message WHERE user_id = ?", Long.class, u.id());
    String first = jdbc.queryForObject("SELECT public_code FROM notify_message WHERE id = ?", String.class, firstId);
    assertThat(first).matches("N-[23456789ABCDEFGHJKMNPQRSTUVWXYZ]{12}");
    assertThat(zh).contains("\"id\":\"" + first + "\"").doesNotContain("\"id\":\"" + firstId + "\"");
    call(post("/api/notifications/" + firstId + "/read"), u.cookie(), null);
    assertThat(call(get("/api/notifications/unread-count"), u.cookie(), null).getContentAsString()).as("内部 id 不认").isEqualTo("{\"count\":2}");
    assertThat(call(post("/api/notifications/" + first + "/read"), other.cookie(), null).getStatus()).isEqualTo(200);
    assertThat(call(get("/api/notifications/unread-count"), u.cookie(), null).getContentAsString()).as("别人标记不了").isEqualTo("{\"count\":2}");
    call(post("/api/notifications/" + first + "/read"), u.cookie(), null);
    assertThat(call(get("/api/notifications/unread-count"), u.cookie(), null).getContentAsString()).isEqualTo("{\"count\":1}");
    call(post("/api/notifications/read-all"), u.cookie(), null);
    assertThat(call(get("/api/notifications/unread-count"), u.cookie(), null).getContentAsString()).isEqualTo("{\"count\":0}");
    assertThat(call(get("/api/notifications"), null, null).getStatus()).isEqualTo(401);
  }

  @Test
  void V30_客户通知文案整理_认证通过不再只说可以提现_减仓改成平掉部分持仓() {
    Map<String, Object> approved = jdbc.queryForMap("SELECT audience, kind, variables, channels, body_zh, body_en FROM notify_template WHERE code = 'KYC_APPROVED'");
    assertThat(approved).containsEntry("audience", "USER").containsEntry("kind", "kyc").containsEntry("variables", "")
        .as("V35（TG 机器人第 1 批）加了 Telegram 渠道").containsEntry("channels", "INBOX,PUSH,EMAIL,TELEGRAM");
    assertThat((String) approved.get("body_zh")).contains("充值、交易、提现均已开通");
    assertThat((String) approved.get("body_en")).contains("Deposits, trading and withdrawals");
    assertThat(jdbc.queryForObject("SELECT variables FROM notify_template WHERE code = 'KYC_REJECTED'", String.class)).isEqualTo("reason");
    assertThat(jdbc.queryForObject("SELECT name_zh FROM notify_template WHERE code = 'KYC_RESULT'", String.class)).startsWith("KYC 结果（旧");
    assertThat(jdbc.queryForObject("SELECT body_zh FROM notify_template WHERE code = 'MARGIN_CALL'", String.class)).contains("平掉部分持仓").doesNotContain("减仓");
    assertThat(jdbc.queryForObject("SELECT body_zh FROM notify_template WHERE code = 'ORDER_FILLED'", String.class)).startsWith("您的限价单").endsWith("已开仓。");
    assertThat(jdbc.queryForObject("SELECT body_zh FROM notify_template WHERE code = 'LIQUIDATED'", String.class)).contains("已按 {price} 强制平仓").doesNotContain("已于");
    // 正文里用到的变量都在 variables 列里（后台模板页按它提示运营、保存时按它检查）
    for (Map<String, Object> t : jdbc.queryForList("SELECT code, variables, title_zh, title_en, body_zh, body_en FROM notify_template WHERE audience = 'USER'")) {
      java.util.Set<String> declared = new java.util.HashSet<>(java.util.Arrays.asList(((String) t.get("variables")).split(",")));
      java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\{([A-Za-z0-9_]+)}").matcher(t.get("title_zh") + "\n" + t.get("title_en") + "\n" + t.get("body_zh") + "\n" + t.get("body_en"));
      while (m.find()) assertThat(declared).as("模板 %s 的变量 %s", t.get("code"), m.group(1)).contains(m.group(1));
    }
  }

  @Test
  void 三个渠道各一条记录_邮件按客户语言发出_关闭推送或邮件后记已跳过_站内信照常_AC25() throws Exception {
    User u = registerClean();
    assertThat(call(get("/api/me/notify-prefs"), u.cookie(), null).getContentAsString()).isEqualTo("{\"push\":true,\"email\":true}");
    notify.toUser(u.id(), "DEPOSIT_CREDITED", Map.of("amount", "100", "chain", "TRC20"));
    assertThat(records(u.id())).containsExactly("INBOX SENT -", "PUSH SKIPPED 没有订阅推送的设备", "EMAIL PENDING -");
    worker.drain();
    assertThat(records(u.id())).last().isEqualTo("EMAIL SENT -");
    MimeMessage zh = mailsTo(u.email()).getLast();
    assertThat(zh.getSubject()).isEqualTo("充值已到账");
    assertThat(body(zh)).isEqualTo("您通过 TRC20 充值的 100 USDT 已到账，现在可以开始交易了。");

    assertThat(call(put("/api/me/notify-prefs"), u.cookie(), "{\"push\":false,\"email\":false}").getContentAsString()).isEqualTo("{\"push\":false,\"email\":false}");
    notify.toUser(u.id(), "DEPOSIT_CREDITED", Map.of("amount", "5", "chain", "BSC"));
    assertThat(records(u.id()).subList(3, 6)).containsExactly("INBOX SENT -", "PUSH SKIPPED 客户关闭了推送", "EMAIL SKIPPED 客户关闭了邮件");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notify_message WHERE user_id = ?", Long.class, u.id())).isEqualTo(2);

    assertThat(call(put("/api/me/notify-lang"), u.cookie(), "{\"lang\":\"en\"}").getStatus()).isEqualTo(200);
    call(put("/api/me/notify-prefs"), u.cookie(), "{\"push\":false,\"email\":true}");
    notify.toUser(u.id(), "WITHDRAW_STATUS", Map.of("orderId", "88", "amount", "50", "status", "REJECTED", "reason", "address risk"));
    worker.drain();
    MimeMessage en = mailsTo(u.email()).getLast();
    assertThat(en.getSubject()).isEqualTo("Withdrawal update");
    assertThat(body(en)).isEqualTo("Your withdrawal 88 (50 USDT) was rejected and the funds have been returned.\nReason: address risk");
    assertThat(mailsTo(u.email())).as("验证码 1 封 + 中文 1 封 + 英文 1 封").hasSize(3);
  }

  @Test
  void 偏好和语言接口校验() throws Exception {
    User u = registerClean();
    MockHttpServletResponse r = call(put("/api/me/notify-prefs"), u.cookie(), "{\"push\":true}");
    assertThat(r.getStatus()).isEqualTo(400);
    assertThat(r.getContentAsString()).contains("\"field\":\"email\"");
    r = call(put("/api/me/notify-lang"), u.cookie(), "{\"lang\":\"fr\"}");
    assertThat(r.getStatus()).isEqualTo(400);
    assertThat(r.getContentAsString()).contains("\"field\":\"lang\"");
  }

  @Test
  void 后台手动发送_原样发送_记录操作人_遵守客户偏好() throws Exception {
    User u = registerClean();
    admin.manual(u.id(), Set.of(NotifyChannel.INBOX, NotifyChannel.EMAIL, NotifyChannel.PUSH), " 系统维护通知 ", "今晚 22:00 维护 10 分钟。", 9);
    String list = call(get("/api/notifications?lang=en"), u.cookie(), null).getContentAsString();
    assertThat(list).contains("\"kind\":\"system\"").contains("\"title\":\"系统维护通知\"").contains("今晚 22:00 维护 10 分钟。");
    assertThat(jdbc.queryForList("SELECT CONCAT(source, ' ', operator_id) FROM notify_record WHERE user_id = ?", String.class, u.id())).containsOnly("MANUAL 9");
    worker.drain();
    MimeMessage m = mailsTo(u.email()).getLast();
    assertThat(m.getSubject()).isEqualTo("系统维护通知");
    assertThat(body(m)).isEqualTo("今晚 22:00 维护 10 分钟。");

    assertThatThrownBy(() -> admin.manual(u.id(), Set.of(), "", "x".repeat(2001), 9)).isInstanceOf(ValidationException.class)
        .satisfies(e -> assertThat(((ValidationException) e).fields()).extracting(ValidationException.Field::field).containsExactly("channels", "title", "body"));
  }

  @Test
  void 邮件发送失败按任务表重试_5次用完记失败_未配置时不重试记失败() throws Exception {
    User u = registerClean();
    MailTransport broken = (to, subject, body) -> {
      throw new jakarta.mail.MessagingException("连接被拒绝");
    };
    NotifyWorker failing = new NotifyWorker(tasks, mapper, broken, accounts, json, webPush, "");
    notify.toUser(u.id(), "DEPOSIT_CREDITED", Map.of("amount", "1", "chain", "BSC"));
    long rid = jdbc.queryForObject("SELECT id FROM notify_record WHERE user_id = ? AND channel = 'EMAIL'", Long.class, u.id());
    long task = taskOf(rid);
    for (int i = 1; i <= 5; i++) {
      jdbc.update("UPDATE common_task SET status = 'RUNNING', attempts = attempts + 1 WHERE id = ?", task);
      failing.handle(tasks.find(task));
      String status = mapper.record(rid).status;
      assertThat(status).as("第 " + i + " 次").isEqualTo(i < 5 ? "PENDING" : "FAILED");
      assertThat(mapper.record(rid).error).contains("连接被拒绝");
    }
    assertThat(tasks.find(task).status()).isEqualTo(TaskStatus.FAILED);

    MailTransport none = (to, subject, body) -> {
      throw new MailTransport.NotConfigured();
    };
    notify.toUser(u.id(), "DEPOSIT_CREDITED", Map.of("amount", "2", "chain", "BSC"));
    long rid2 = jdbc.queryForObject("SELECT MAX(id) FROM notify_record WHERE user_id = ? AND channel = 'EMAIL'", Long.class, u.id());
    long task2 = taskOf(rid2);
    jdbc.update("UPDATE common_task SET status = 'RUNNING', attempts = attempts + 1 WHERE id = ?", task2);
    new NotifyWorker(tasks, mapper, none, accounts, json, webPush, "").handle(tasks.find(task2));
    assertThat(mapper.record(rid2).status).isEqualTo("FAILED");
    assertThat(mapper.record(rid2).error).isEqualTo("邮件未配置");
    assertThat(tasks.find(task2).status()).isEqualTo(TaskStatus.SUCCEEDED);
  }

  long taskOf(long recordId) {
    return jdbc.queryForObject("SELECT id FROM common_task WHERE task_type = 'MAIL_SEND' AND JSON_EXTRACT(payload, '$.recordId') = ?", Long.class, recordId);
  }

  @Test
  void UX9_注册发欢迎站内信_引导认证和充值_只发站内信_中英文() throws Exception {
    User u = register();
    assertThat(records(u.id())).as("只有站内信，不推送、不发邮件").containsExactly("INBOX SENT -");
    assertThat(mailsTo(u.email())).as("只有注册验证码一封邮件").hasSize(1);
    String zh = call(get("/api/notifications?lang=zh-CN"), u.cookie(), null).getContentAsString();
    assertThat(zh).contains("\"total\":1").contains("\"kind\":\"system\"").contains("\"title\":\"欢迎来到 Trading\"")
        .contains("完成身份认证").contains("充值 USDT").contains("新手引导");
    String en = call(get("/api/notifications?lang=en"), u.cookie(), null).getContentAsString();
    assertThat(en).contains("\"title\":\"Welcome to Trading\"").contains("Verify your identity").contains("Deposit USDT");
    assertThat(call(get("/api/notifications/unread-count"), u.cookie(), null).getContentAsString()).isEqualTo("{\"count\":1}");
  }

  @Test
  void UX9_UX11_V31_新模板只发站内信_热钱包余额模板改成币种加余额不足() {
    for (String code : List.of("POSITION_OPENED", "POSITION_CLOSED", "POSITION_PARTIAL_CLOSED", "WELCOME")) {
      Map<String, Object> t = jdbc.queryForMap("SELECT audience, kind, channels, body_zh, body_en FROM notify_template WHERE code = ?", code);
      // 只发站内信（不推送、不发邮件）；V35（TG 机器人第 1 批）给开平仓加了 Telegram 渠道（只发给有 TG 账户的客户），欢迎信不加
      assertThat(t).as(code).containsEntry("audience", "USER").containsEntry("channels", "WELCOME".equals(code) ? "INBOX" : "INBOX,TELEGRAM");
      assertThat((String) t.get("body_en")).as(code + " 英文里没有中文").doesNotContainPattern("[\\u4e00-\\u9fff]");
    }
    assertThat(jdbc.queryForObject("SELECT kind FROM notify_template WHERE code = 'POSITION_OPENED'", String.class)).isEqualTo("fill");
    assertThat(jdbc.queryForObject("SELECT kind FROM notify_template WHERE code = 'WELCOME'", String.class)).isEqualTo("system");
    Rows.TemplateRow hot = mapper.template("HOT_WALLET_LOW");
    Render.Text zh = Render.render(hot, Map.of("chain", "TRC20", "address", "TXyz", "what", "TRX"), Render.ZH);
    assertThat(zh.body()).isEqualTo("TRC20 热钱包 TXyz 的 TRX 余额不足，提现暂停上链，请补充。");
    Render.Text en = Render.render(hot, Map.of("chain", "BSC", "address", "0xabc", "what", "BNB"), Render.EN);
    assertThat(en.body()).startsWith("The BNB balance of the BSC hot wallet 0xabc is too low.").doesNotContainPattern("[\\u4e00-\\u9fff]");
  }

  @Test
  void 只能用发给客户的模板通知客户() {
    assertThatThrownBy(() -> notify.toUser(1, "EMAIL_CODE", Map.of())).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> notify.toUser(1, "NOT_EXIST", Map.of())).isInstanceOf(IllegalArgumentException.class);
  }
}
