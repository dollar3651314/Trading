package app.trading.account.auth;

import java.security.SecureRandom;
import java.util.Locale;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

/**
 * 对外客户号（11/30 Amos 生产反馈：「开户成功，客户号 #2」暴露了平台用户数；也违反 C128"内部编号不出现在页面、邮件、导出里"）。
 * <ul>
 *   <li>8 位，字母表 {@link #ALPHABET}（31 个字符，去掉容易看错的 0 O 1 I L），{@link SecureRandom} 随机生成、存在 {@code account_user.customer_code}（唯一键）；
 *       31^8 ≈ 8.5 千亿种。做法借鉴 NanoID（MIT）的"自定义字母表 + 密码学随机数"，字母表长度不是 2 的幂，所以用拒绝采样避免偏差；</li>
 *   <li><b>为什么存随机值、不用 Hashids / Sqids 之类把内部 ID 编码出来</b>：编码是可逆的（Sqids 没有密钥，Hashids 的盐也不算密钥），
 *       拿到算法和字母表就能解回顺序 ID，照样能数出用户数；随机值和内部 ID 没有关系；</li>
 *   <li>客户看得到的地方（机器人消息、网页「我的」、邮件和站内信、找回申请、网页冻结申请）一律用它；后台两个都显示、都能搜；</li>
 *   <li>输入时不分大小写，忽略空格、横线和开头的 #；只认这个格式（<b>纯数字的内部 ID 不认</b>）。</li>
 * </ul>
 */
@Component
public class CustomerCodes {

  public static final String ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";
  public static final int LENGTH = 8;
  private static final java.util.regex.Pattern FORMAT = java.util.regex.Pattern.compile("[" + ALPHABET + "]{" + LENGTH + "}");
  private static final SecureRandom RANDOM = new SecureRandom();

  private final AuthMapper mapper;

  CustomerCodes(AuthMapper mapper) {
    this.mapper = mapper;
  }

  /** 新的随机客户号 */
  public static String newCode() {
    char[] out = new char[LENGTH];
    int n = ALPHABET.length();
    int limit = 256 - 256 % n; // 拒绝采样：只用 [0, limit) 里的字节，每个字符等概率
    byte[] buf = new byte[LENGTH * 2];
    int i = 0;
    while (i < LENGTH) {
      RANDOM.nextBytes(buf);
      for (byte b : buf) {
        int v = b & 0xff;
        if (v < limit && i < LENGTH) out[i++] = ALPHABET.charAt(v % n);
      }
    }
    return new String(out);
  }

  /** 规范化客户输入：去掉空格、横线、开头的 #，转大写；格式不对返回 null */
  public static String normalize(String input) {
    if (input == null) return null;
    String v = input.strip().replaceFirst("^#", "").replaceAll("[\\s-]", "").toUpperCase(Locale.ROOT);
    return FORMAT.matcher(v).matches() ? v : null;
  }

  /** 这个客户的对外客户号；还没有（V45 之前的测试数据等）就当场补一个 */
  public String of(long userId) {
    String c = mapper.customerCode(userId);
    if (c != null) return c;
    for (int i = 0; i < 5; i++) {
      try {
        mapper.fillCustomerCode(userId, newCode());
      } catch (DuplicateKeyException e) {
        continue; // 撞号（几乎不会）：换一个再试
      }
      c = mapper.customerCode(userId);
      if (c != null) return c;
    }
    throw new IllegalStateException("客户号生成失败 user=" + userId);
  }

  /** 按客户输入的客户号找内部 ID（格式不对、没有这个客户号都为空） */
  public Optional<Long> userIdOf(String input) {
    String c = normalize(input);
    return c == null ? Optional.empty() : Optional.ofNullable(mapper.userIdByCustomerCode(c));
  }
}
