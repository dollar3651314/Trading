package app.trading.common.web;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 12/01 按金额下单：杠杆（倍数）从整数改成两位小数（迁移 V53）。接口里照旧输出成 JSON 数字：整数倍（按手数的全部）还是整数 100，
 * 按金额的是最多两位小数 840.42（不用科学计数法）。
 */
public final class Leverage {
  private Leverage() {}

  public static Number json(BigDecimal v) {
    if (v == null) return null;
    BigDecimal s = v.setScale(2, RoundingMode.HALF_UP);
    if (s.remainder(BigDecimal.ONE).signum() == 0) return s.longValueExact();
    return s.stripTrailingZeros();
  }
}
