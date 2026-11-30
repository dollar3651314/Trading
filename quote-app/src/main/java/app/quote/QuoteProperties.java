package app.quote;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * 报价参数（quote.yml 的 quote.market）。质量守卫的阈值沿用拆分前（功能地图 M-05、M-06）。
 *
 * @param source 报价模式：none（不启动报价源，测试里直接喂报价）、simulated（开发和测试环境：配了 token 的真实报价源接管它覆盖的品种，其余模拟）、
 *     live（生产：只用真实报价源）
 * @param guards 11/30 审查 🟡1：按品种类别（fx、metal…）覆盖质量守卫的点差、单次跳变、短时波动阈值；没写的类别用上面的全局值
 * @param rebaseAfter 11/30 审查 🟡1：异常的报价不再记成基准价；最后一次正常报价超过这么久（例如休市、断线、真的跳空）才用新价重新起算基准
 */
@ConfigurationProperties(prefix = "quote.market")
public record QuoteProperties(
    String source,
    Duration simulatedInterval,
    Duration staleAfter,
    Duration unchangedMaxAge,
    BigDecimal maxSpreadRate,
    BigDecimal maxTickJumpRate,
    BigDecimal maxVolatilityRate,
    Duration volatilityWindow,
    Map<String, Guard> guards,
    Duration rebaseAfter) {

  /** 一类品种的质量守卫阈值；为空的项用全局值 */
  public record Guard(BigDecimal maxSpreadRate, BigDecimal maxTickJumpRate, BigDecimal maxVolatilityRate) {}

  @ConstructorBinding
  public QuoteProperties {
    Map<String, Guard> g = new LinkedHashMap<>();
    if (guards != null) guards.forEach((k, v) -> g.put(k.strip().toLowerCase(Locale.ROOT), v));
    guards = Map.copyOf(g);
    rebaseAfter = rebaseAfter == null || !rebaseAfter.isPositive() ? Duration.ofMinutes(5) : rebaseAfter;
  }

  /** 原来的参数（没有按类别的阈值）：测试和老代码用 */
  public QuoteProperties(String source, Duration simulatedInterval, Duration staleAfter, Duration unchangedMaxAge, BigDecimal maxSpreadRate,
      BigDecimal maxTickJumpRate, BigDecimal maxVolatilityRate, Duration volatilityWindow) {
    this(source, simulatedInterval, staleAfter, unchangedMaxAge, maxSpreadRate, maxTickJumpRate, maxVolatilityRate, volatilityWindow, null, null);
  }

  /** 这个类别的阈值（类别为空或没配时全是全局值） */
  public Guard guard(String category) {
    Guard c = category == null ? null : guards.get(category.toLowerCase(Locale.ROOT));
    if (c == null) return new Guard(maxSpreadRate, maxTickJumpRate, maxVolatilityRate);
    return new Guard(c.maxSpreadRate() != null ? c.maxSpreadRate() : maxSpreadRate, c.maxTickJumpRate() != null ? c.maxTickJumpRate() : maxTickJumpRate,
        c.maxVolatilityRate() != null ? c.maxVolatilityRate() : maxVolatilityRate);
  }
}
