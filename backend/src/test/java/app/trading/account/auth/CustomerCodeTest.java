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

  /*
   * 11/30 偶发失败的原因（CI 运行 46367433942，"Duplicate entry '92EZPCQG'"；开发机实测）：V45 的补号用 MySQL 的 RAND()，
   * 它是一个很弱的递推（seed1 = 3·seed1 + seed2，seed2 = seed1 + seed2 + 33，模 2^30−1），连续 8 次取值高度相关，
   * 拼出来的 8 位客户号实际只落在约 1,500 万种里（不是 31^8 ≈ 8.5 千亿）：同一会话 30 万个有约 3,000 个重复，
   * 两个会话各 30 万个有约 6,000 个相同。以前这两个用例直接在共用的 account_user 上跑补号，会顺带给别的测试插进来的、
   * 没有客户号的行补号，和以前补出来的号撞上唯一键就失败。现在：在一张临时建的同结构表上执行 V45 的原文（只把表名换掉），
   * 并且固定这个连接的 RAND 种子（rand_seed1 / rand_seed2），结果每次都一样，不受别的测试和以前跑过的数据影响。
   */
  static final long SEED1 = 271828182L;
  static final long SEED2 = 314159265L;

  /**
   * 在临时表上执行一段 SQL 脚本（V45 原文，表名换成 table），同一个连接、先固定 RAND 种子。
   * run 是第几次执行：每次的种子不同（真实环境里每次迁移也是新的会话、新的种子；同一个种子再跑一遍会从头再出同样的号）
   */
  void runOn(String table, String script, int run) {
    String sql = script.replace("account_user", table);
    jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) con -> {
      try (var st = con.createStatement()) {
        // 种子要相差很远：RAND() 的第一个值 ≈ (3·seed1 + seed2) / (2^30−1)，种子只差几的话头几位会一模一样（开发机实测）
        long s1 = (SEED1 + 104_729L * run * run + 7_919L * run) % 0x3FFFFFFFL;
        long s2 = (SEED2 + 1_299_709L * run) % 0x3FFFFFFFL;
        st.execute("SET SESSION rand_seed1 = " + s1 + ", rand_seed2 = " + s2 + ", cte_max_recursion_depth = 30000");
      }
      org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(con,
          new org.springframework.core.io.ByteArrayResource(sql.getBytes(StandardCharsets.UTF_8)));
      return null;
    });
  }

  String probeTable() {
    return "v45_probe_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
  }

  @Test
  void 迁移V45可以重跑_第一次加列和唯一键_再跑跳过_不报错_不改已有客户号() throws Exception {
    String v45 = new ClassPathResource("db/migration/V45__customer_code.sql").getContentAsString(StandardCharsets.UTF_8);
    String t = probeTable();
    // 同结构的临时表，去掉客户号列和唯一键 = V45 之前的样子
    jdbc.execute("CREATE TABLE " + t + " LIKE account_user");
    try {
      jdbc.execute("ALTER TABLE " + t + " DROP INDEX uk_account_user_customer_code, DROP COLUMN customer_code");
      for (int k = 0; k < 3; k++) jdbc.update("INSERT INTO " + t + " (email, password_hash, status) VALUES (?, 'x', 'ACTIVE')", "old-" + k + "@example.com");
      runOn(t, v45, 1);
      runOn(t, v45, 2);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND INDEX_NAME = ?",
          Integer.class, t, "uk_" + t + "_customer_code")).as("唯一键加上了，重跑不重复加").isPositive();
      List<String> codes = jdbc.queryForList("SELECT customer_code FROM " + t + " ORDER BY id", String.class);
      assertThat(codes).as("没有客户号的都补上").hasSize(3).allMatch(c -> c != null && c.matches(FORMAT)).doesNotHaveDuplicates();
      // 已有客户号的不变；后来又没有客户号的（例如旧代码插入的）重跑时补上
      jdbc.update("UPDATE " + t + " SET customer_code = NULL WHERE email = 'old-2@example.com'");
      runOn(t, v45, 3);
      List<String> again = jdbc.queryForList("SELECT customer_code FROM " + t + " ORDER BY id", String.class);
      assertThat(again.subList(0, 2)).as("已有的客户号不变").isEqualTo(codes.subList(0, 2));
      assertThat(again.get(2)).matches(FORMAT);
      assertThat(again).doesNotHaveDuplicates();
    } finally {
      jdbc.execute("DROP TABLE IF EXISTS " + t);
    }
    // 真实表：Flyway 已经跑过 V45，列和唯一键都在；模板里客户看得到的"客户号 #{userId}"换成了对外客户号
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'account_user' AND INDEX_NAME = 'uk_account_user_customer_code'", Integer.class))
        .isPositive();
    assertThat(jdbc.queryForObject("SELECT body_zh FROM notify_template WHERE code = 'TELEGRAM_LINK_CHANGED'", String.class))
        .contains("客户号 {customerCode}").doesNotContain("{userId}");
  }

  @Test
  void 迁移V45的补号语句_给没有客户号的老客户补上_格式对_互不相同_已有的不动() throws Exception {
    String sql = new ClassPathResource("db/migration/V45__customer_code.sql").getContentAsString(StandardCharsets.UTF_8);
    int i = sql.indexOf("UPDATE account_user SET customer_code");
    String backfill = sql.substring(i, sql.indexOf(';', i) + 1);
    String t = probeTable();
    jdbc.execute("CREATE TABLE " + t + " LIKE account_user"); // 同结构，带客户号的唯一键
    try {
      for (int k = 0; k < 5; k++) jdbc.update("INSERT INTO " + t + " (email, password_hash, status) VALUES (?, 'x', 'ACTIVE')", "old-" + k + "@example.com");
      jdbc.update("INSERT INTO " + t + " (email, password_hash, status, customer_code) VALUES ('new@example.com', 'x', 'ACTIVE', '23456789')");
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + t + " WHERE customer_code IS NULL", Integer.class)).as("老数据（没走开户代码）没有客户号").isEqualTo(5);
      runOn(t, backfill, 1);
      List<String> codes = jdbc.queryForList("SELECT customer_code FROM " + t + " WHERE email LIKE 'old-%'", String.class);
      assertThat(codes).hasSize(5).allMatch(c -> c != null && c.matches(FORMAT)).doesNotHaveDuplicates().doesNotContain("23456789");
      assertThat(jdbc.queryForObject("SELECT customer_code FROM " + t + " WHERE email = 'new@example.com'", String.class)).as("已有客户号的不动").isEqualTo("23456789");
    } finally {
      jdbc.execute("DROP TABLE IF EXISTS " + t);
    }
    // 应用里取客户号时，万一还有没补上的，当场补（SecureRandom，不用 RAND()）
    String tag = UUID.randomUUID().toString().substring(0, 8);
    jdbc.update("INSERT INTO account_user (email, password_hash, status) VALUES (?, 'x', 'ACTIVE')", "old-" + tag + "@example.com");
    long id = jdbc.queryForObject("SELECT id FROM account_user WHERE email = ?", Long.class, "old-" + tag + "@example.com");
    assertThat(jdbc.queryForObject("SELECT customer_code FROM account_user WHERE id = ?", String.class, id)).isNull();
    assertThat(accounts.customerCode(id)).matches(FORMAT);
    assertThat(jdbc.queryForObject("SELECT customer_code FROM account_user WHERE id = ?", String.class, id)).matches(FORMAT).isEqualTo(accounts.customerCode(id));
  }

  /** 记录原因：MySQL 的 RAND() 拼 8 位客户号时重复得远比随机多（同一会话 2 万个就能看到，均匀随机时期望约 0.0002 个） */
  @Test
  void MySQL的RAND拼客户号重复率远高于均匀随机_所以测试固定种子并且不在共用表上补号() {
    String t = probeTable();
    jdbc.execute("CREATE TABLE " + t + " (id INT PRIMARY KEY, c CHAR(8))");
    try {
      runOn(t, "INSERT INTO " + t + " (id) WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 20000) SELECT i FROM n;", 0);
      String sql = new ClassPathResource("db/migration/V45__customer_code.sql").getContentAsString(StandardCharsets.UTF_8);
      int i = sql.indexOf("UPDATE account_user SET customer_code");
      String expr = sql.substring(sql.indexOf("CONCAT(", i), sql.indexOf("WHERE customer_code IS NULL", i)).strip();
      runOn(t, "UPDATE " + t + " SET c = " + expr + ";", 1);
      int distinct = jdbc.queryForObject("SELECT COUNT(DISTINCT c) FROM " + t, Integer.class);
      assertThat(20000 - distinct).as("重复的个数").isPositive();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    } finally {
      jdbc.execute("DROP TABLE IF EXISTS " + t);
    }
  }
}
