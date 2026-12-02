package app.trading.admin.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import app.trading.common.config.ConfigKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** 12/02 邮件发送开关在系统配置页（分组 mail）：没有这一行时显示环境默认；只认三个值；高危、要原因、写审计；改了立即生效。 */
class MailSwitchAdminTest extends AdminTestSupport {

  final ObjectMapper json = new ObjectMapper();

  @AfterEach
  void reset() {
    jdbc.update("DELETE FROM common_config WHERE config_key = ?", ConfigKey.MAIL_MODE.key);
    config.refresh();
  }

  JsonNode mailRow(Admin a) throws Exception {
    for (JsonNode c : json.readTree(call(get("/api/admin/configs"), a.cookie(), null).getContentAsString())) if (c.get("key").asString().equals("mail.mode")) return c;
    throw new AssertionError("系统配置页没有 mail.mode");
  }

  @Test
  void 系统配置页_显示环境默认_只认三个值_要原因_写高危审计_立即生效() throws Exception {
    Admin s = superAdmin();
    JsonNode row = mailRow(s);
    assertThat(row.get("value").asString()).as("库里没有：显示环境默认（测试 profile ALL）").isEqualTo("ALL");
    assertThat(row.get("group").asString()).isEqualTo("mail");
    assertThat(row.get("unit").asString()).isEqualTo("text");

    assertThat(call(put("/api/admin/configs/mail.mode"), s.cookie(), "{\"value\":\"NONE\"}").getStatus()).as("要原因").isEqualTo(400);
    assertThat(call(put("/api/admin/configs/mail.mode"), s.cookie(), "{\"value\":\"SOME\",\"reason\":\"x\"}").getStatus()).isEqualTo(400);
    MockHttpServletResponse ok = call(put("/api/admin/configs/mail.mode"), s.cookie(), "{\"value\":\"alerts_only\",\"reason\":\"测试环境省额度\"}");
    assertThat(ok.getStatus()).as(ok.getContentAsString()).isEqualTo(200);
    assertThat(json.readTree(ok.getContentAsString()).get("value").asString()).isEqualTo("ALERTS_ONLY");
    assertThat(config.text(ConfigKey.MAIL_MODE, null)).isEqualTo("ALERTS_ONLY");
    assertThat(mailRow(s).get("value").asString()).isEqualTo("ALERTS_ONLY");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM admin_audit_log WHERE action = 'config.update' AND target = 'mail.mode' AND high_risk = 1 AND result = 'SUCCESS' "
        + "AND reason = '测试环境省额度'", Long.class)).isEqualTo(1);
  }

  @Test
  void 没有系统配置编辑权限不能改() throws Exception {
    Admin v = withRoles(role(Permission.CONFIG_VIEW));
    assertThat(call(put("/api/admin/configs/mail.mode"), v.cookie(), "{\"value\":\"NONE\",\"reason\":\"x\"}").getStatus()).isEqualTo(403);
  }
}
