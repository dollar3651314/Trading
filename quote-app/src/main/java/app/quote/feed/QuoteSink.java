package app.quote.feed;

import java.math.BigDecimal;
import java.time.Instant;

/** 报价源解析出的一条买卖价（代码是数据商的代码，还没换成平台品种），交给 {@link QuoteRouter} */
public interface QuoteSink {

  /**
   * @param feed 报价源名字（alltick / itick / binance）
   * @param code 数据商的品种代码（iTick 是 "代码$地区"）
   * @param time 数据商给的报价时间；没有时为空（用收到的时间）
   */
  void onQuote(String feed, String code, BigDecimal bid, BigDecimal ask, Instant time);

  /**
   * 数据商自己标了"这个品种的报价过期了"（biquote 的 {@code stale=true}）：{@link QuoteRouter} 把这个品种暂停开仓、尽快切备源（11/30 安全措施 1）。
   * 不支持的报价源不调用
   */
  default void onStale(String feed, String code, boolean stale) {}
}
