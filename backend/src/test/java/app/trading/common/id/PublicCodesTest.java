package app.trading.common.id;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** 公开编号（V46，方案 A）：生成器、规范化（纯数字内部 ID 不认）、迁移可以重跑并给老数据补号。实际执行（真实 MySQL）。 */
@SpringBootTest
@ActiveProfiles("test")
class PublicCodesTest {

  static final List<String> TABLES = List.of("account_recovery", "notify_message", "wallet_whitelist", "trading_ledger");

  @Autowired JdbcTemplate jdbc;
  @Autowired javax.sql.DataSource dataSource;

  @Test
  void 前缀加12位_字母表没有易混淆字符_不重复_输入宽松_纯数字不认() {
    Set<String> seen = new HashSet<>();
    for (int i = 0; i < 20_000; i++) seen.add(PublicCodes.ledger());
    assertThat(seen).hasSize(20_000).allMatch(c -> c.matches("L-[" + PublicCodes.ALPHABET + "]{12}"));
    assertThat(PublicCodes.recovery()).startsWith("R-");
    assertThat(PublicCodes.notification()).startsWith("N-");
    assertThat(PublicCodes.whitelist()).startsWith("W-");
    String c = PublicCodes.recovery();
    assertThat(PublicCodes.normalize(" #" + c.toLowerCase() + " ", 'R')).isEqualTo(c);
    assertThat(PublicCodes.normalize(c, 'W')).as("前缀不对").isNull();
    assertThat(PublicCodes.normalize("12345", 'R')).isNull();
    assertThat(PublicCodes.normalize(null, 'R')).isNull();
  }

  @Test
  void 迁移V46可以重跑_给没有公开编号的老数据补上_唯一键都在() {
    jdbc.update("INSERT INTO account_recovery (kind, user_id, status, created_at) VALUES ('PIN_RESET', 1, 'CANCELLED', NOW(3))");
    long legacy = jdbc.queryForObject("SELECT MAX(id) FROM account_recovery", Long.class);
    assertThat(jdbc.queryForObject("SELECT public_code FROM account_recovery WHERE id = ?", String.class, legacy)).as("直接插的老数据没有编号").isNull();
    var script = new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(new ClassPathResource("db/migration/V46__public_codes.sql"));
    script.execute(dataSource);
    script.execute(dataSource);
    assertThat(jdbc.queryForObject("SELECT public_code FROM account_recovery WHERE id = ?", String.class, legacy)).matches("R-[" + PublicCodes.ALPHABET + "]{12}");
    for (String t : TABLES) {
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + t + " WHERE public_code IS NULL", Integer.class)).as(t).isZero();
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND INDEX_NAME = ?",
          Integer.class, t, "uk_" + t + "_public_code")).as(t).isPositive();
    }
    assertThat(jdbc.queryForObject("SELECT body_zh FROM notify_template WHERE code = 'RECOVERY_REQUESTED'", String.class)).doesNotContain("#{id}").contains("{id}");
    assertThat(jdbc.queryForObject("SELECT body_zh FROM notify_template WHERE code = 'OPS_RECOVERY_APPROVED'", String.class)).as("员工告警照旧").contains("#{id}");
  }
}
