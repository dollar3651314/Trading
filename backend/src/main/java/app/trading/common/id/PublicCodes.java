package app.trading.common.id;

import java.security.SecureRandom;
import java.util.Locale;

/**
 * 客户看得到的编号（C128；11/30 Amos 选方案 A：客户能看到的顺序编号全部换成不连续的公开编号）。
 * <ul>
 *   <li>字母表 {@link #ALPHABET}：31 个字符，去掉容易看错的 0 O 1 I L（和对外客户号同一套）；{@link SecureRandom} + 拒绝采样（借鉴 NanoID 的做法，MIT），每个字符等概率；</li>
 *   <li>业务记录的公开编号是"类型字母-12 位"（例如 {@code R-K7M2Q9XA4BCD}）：前缀方便客服一眼看出是什么（R 找回申请、N 站内信、W 白名单、L 资金流水）；
 *       12 位 = 31^12 ≈ 7.9×10^17 种，资金流水这种量大的表撞号的概率也可以忽略（唯一键兜底）；</li>
 *   <li>存在各表的 {@code public_code} 列（唯一键），接口只收发它，进来时在接口边界换成内部 ID（带客户号一起查，别人的编号查不到）。</li>
 * </ul>
 * 订单、持仓、提现、充值另有 V22 起的雪花编号 {@code public_no}（不是连续计数、和支付接口层的单号对应），这次不换。
 */
public final class PublicCodes {

  public static final String ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";
  /** 业务记录公开编号随机部分的长度 */
  public static final int LENGTH = 12;
  private static final SecureRandom RANDOM = new SecureRandom();

  private PublicCodes() {}

  /** n 位随机字符 */
  public static String random(int n) {
    char[] out = new char[n];
    int size = ALPHABET.length();
    int limit = 256 - 256 % size;
    byte[] buf = new byte[n * 2];
    int i = 0;
    while (i < n) {
      RANDOM.nextBytes(buf);
      for (byte b : buf) {
        int v = b & 0xff;
        if (v < limit && i < n) out[i++] = ALPHABET.charAt(v % size);
      }
    }
    return new String(out);
  }

  /** 新的业务记录公开编号：前缀-12 位 */
  public static String newCode(char prefix) {
    return prefix + "-" + random(LENGTH);
  }

  public static String recovery() {
    return newCode('R');
  }

  public static String notification() {
    return newCode('N');
  }

  public static String whitelist() {
    return newCode('W');
  }

  public static String ledger() {
    return newCode('L');
  }

  /** 规范化客户传来的编号（大小写不敏感、去掉空格和开头的 #）；格式不对（包括纯数字的内部 ID）返回 null */
  public static String normalize(String input, char prefix) {
    if (input == null) return null;
    String v = input.strip().replaceFirst("^#", "").replaceAll("\\s", "").toUpperCase(Locale.ROOT);
    return v.matches(prefix + "-[" + ALPHABET + "]{" + LENGTH + "}") ? v : null;
  }
}
