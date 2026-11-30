package app.trading.account.auth;

import static org.assertj.core.api.Assertions.assertThat;

import app.trading.account.api.AccountApi;
import app.trading.account.api.CustomerAdminApi;
import app.trading.account.api.TelegramAccountApi;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * 对外客户号（V45，11/30 Amos 生产反馈 + C128）：开户时随机生成 8 位、不连续；迁移给已有客户补上；
 * 输入不分大小写、可带空格横线 #；纯数字的内部 ID 不认；后台能按它搜。实际执行（真实 MySQL）。
 */
@SpringBootTest
@ActiveProfiles("test")
class CustomerCodeTest {

  static final String FORMAT = "[" + CustomerCodes.ALPHABET + "]{8}";

  @Autowired JdbcTemplate jdbc;
  @Autowired AccountApi accounts;
  @Autowired TelegramAccountApi telegram;
  @Autowired CustomerAdminApi admin;

  @Test
  void 随机生成_8位_字母表里没有容易混淆的字符_不重复() {
    assertThat(CustomerCodes.ALPHABET).doesNotContain("0").doesNotContain("O").doesNotContain("1").doesNotContain("I").doesNotContain("L").hasSize(31);
    Set<String> seen = new HashSet<>();
    for (int i = 0; i < 20_000; i++) {
      String c = CustomerCodes.newCode();
      assertThat(c).matches(FORMAT);
      seen.add(c);
    }
    assertThat(seen).as("2 万个里不该撞").hasSize(20_000);
  }

  @Test
  void 开户时就有客户号_和内部ID无关_按客户号找得回来_输入宽松_纯数字ID不认() {
    long a = telegram.openAccount(8_100_000_000L + ThreadLocalRandom.current().nextLong(1_000_000_000L), null).userId();
    long b = telegram.openAccount(8_100_000_000L + ThreadLocalRandom.current().nextLong(1_000_000_000L), null).userId();
    String ca = jdbc.queryForObject("SELECT customer_code FROM account_user WHERE id = ?", String.class, a);
    String cb = jdbc.queryForObject("SELECT customer_code FROM account_user WHERE id = ?", String.class, b);
    assertThat(ca).matches(FORMAT).isEqualTo(accounts.customerCode(a)).doesNotContain(String.valueOf(a));
    assertThat(cb).matches(FORMAT).isNotEqualTo(ca);
    assertThat(accounts.userIdByCustomerCode(ca)).contains(a);
    assertThat(accounts.userIdByCustomerCode(" #" + ca.substring(0, 4).toLowerCase() + "-" + ca.substring(4) + " ")).contains(a);
    assertThat(accounts.userIdByCustomerCode(String.valueOf(a))).as("纯数字的内部 ID 不认").isEmpty();
    assertThat(accounts.userIdByCustomerCode("#" + a)).isEmpty();
    assertThat(accounts.userIdByCustomerCode("ZZZZZZZZ")).isEmpty();
    assertThat(accounts.userIdByCustomerCode(null)).isEmpty();
  }

  @Test
  void 后台能按对外客户号和内部ID搜到同一个客户_两个都显示() {
    long a = telegram.openAccount(8_200_000_000L + ThreadLocalRandom.current().nextLong(1_000_000_000L), null).userId();
    String code = accounts.customerCode(a);
    var byCode = admin.customers(code.toLowerCase(), null, null, 0, 10).items();
    assertThat(byCode).extracting(CustomerAdminApi.Customer::id).containsExactly(a);
    assertThat(byCode.getFirst().customerCode()).isEqualTo(code);
    assertThat(admin.customers(String.valueOf(a), null, null, 0, 50).items()).extracting(CustomerAdminApi.Customer::id).contains(a);
  }

  @Autowired javax.sql.DataSource dataSource;

  @Test
  void 迁移V45可以重跑_列和唯一键已在时跳过_不报错_不改已有客户号() {
    long a = telegram.openAccount(8_300_000_000L + ThreadLocalRandom.current().nextLong(1_000_000_000L), null).userId();
    String before = accounts.customerCode(a);
    var script = new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(new ClassPathResource("db/migration/V45__customer_code.sql"));
    script.execute(dataSource);
    script.execute(dataSource);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'account_user' AND INDEX_NAME = 'uk_account_user_customer_code'", Integer.class))
        .isPositive();
    assertThat(accounts.customerCode(a)).as("已有的客户号不变").isEqualTo(before);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_user WHERE customer_code IS NULL", Integer.class)).as("没有客户号的都补上").isZero();
    assertThat(jdbc.queryForObject("SELECT body_zh FROM notify_template WHERE code = 'TELEGRAM_LINK_CHANGED'", String.class))
        .contains("客户号 {customerCode}").doesNotContain("{userId}");
  }

  @Test
  void 迁移V45的补号语句_给没有客户号的老客户补上_格式对_互不相同() throws Exception {
    String sql = new ClassPathResource("db/migration/V45__customer_code.sql").getContentAsString(StandardCharsets.UTF_8);
    int i = sql.indexOf("UPDATE account_user SET customer_code");
    String backfill = sql.substring(i, sql.indexOf(';', i));
    String tag = UUID.randomUUID().toString().substring(0, 8);
    for (int k = 0; k < 5; k++) jdbc.update("INSERT INTO account_user (email, password_hash, status) VALUES (?, 'x', 'ACTIVE')", "old-" + tag + "-" + k + "@example.com");
    List<Long> ids = jdbc.queryForList("SELECT id FROM account_user WHERE email LIKE ?", Long.class, "old-" + tag + "-%");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_user WHERE email LIKE ? AND customer_code IS NULL", Integer.class, "old-" + tag + "-%"))
        .as("老数据（没走开户代码）没有客户号").isEqualTo(5);
    jdbc.update(backfill);
    List<String> codes = jdbc.queryForList("SELECT customer_code FROM account_user WHERE email LIKE ?", String.class, "old-" + tag + "-%");
    assertThat(codes).hasSize(5).allMatch(c -> c != null && c.matches(FORMAT)).doesNotHaveDuplicates();
    // 应用里取客户号时，万一还有没补上的，当场补
    jdbc.update("UPDATE account_user SET customer_code = NULL WHERE id = ?", ids.getFirst());
    assertThat(accounts.customerCode(ids.getFirst())).matches(FORMAT);
    assertThat(jdbc.queryForObject("SELECT customer_code FROM account_user WHERE id = ?", String.class, ids.getFirst())).matches(FORMAT);
  }
}
