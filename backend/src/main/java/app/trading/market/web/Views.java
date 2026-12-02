package app.trading.market.web;

import app.trading.market.api.MarketApi;
import app.trading.market.api.SymbolSpec;
import app.quote.protocol.Message;
import app.trading.market.quote.QuoteBook;
import app.trading.market.quote.RecentTicks;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;

/** 返回给客户端的格式，和前端 src/api/types.ts 的 SymbolInfo、Quote、Kline、Tick 一致。价格按品种小数位输出成字符串。 */
final class Views {
  private Views() {}

  record SymbolView(String code, String nameZh, String nameEn, String category, int digits, String contractSize, String unit, String baseCcy, String quoteCcy,
      int maxLeverage, String minLots, String maxLots, String lotStep, String feeRate, String maintenanceMarginRate, boolean hot, boolean openPaused,
      boolean tradingOpen, boolean tradable, String defaultOrderMode) {}

  record QuoteView(String symbol, String bid, String ask, String open, String high, String low, String quoteToUsd, String time) {}

  record KlineView(long time, String open, String high, String low, String close, String volume) {}

  /** Tick 图的一笔：time 是毫秒级 Unix 时间戳，bid、ask 已含加点 */
  record TickView(long time, String bid, String ask) {}

  static String plain(BigDecimal v) {
    return v.stripTrailingZeros().toPlainString();
  }

  static String price(BigDecimal v, int digits) {
    return v.setScale(digits, RoundingMode.HALF_UP).toPlainString();
  }

  /**
   * openPaused：品种自己的暂停开仓，或两家报价源偏差过大暂停开仓（客户端都显示"暂停开仓"，不区分原因）。
   * tradable（第 3 批，原型 P3）：现在的报价源有"交易用途"授权（测试环境总是 true）；false 时客户端标"暂不开放交易"、下单按钮灰（TQ-11 A）
   */
  /** defaultOrderMode（12/01）：客户端默认的下单方式 lots / amount */
  static SymbolView symbol(SymbolSpec s, boolean open, boolean deviationPaused, boolean tradable, String defaultOrderMode) {
    return new SymbolView(s.code(), s.nameZh(), s.nameEn(), s.category(), s.digits(), plain(s.contractSize()), s.unit(), s.baseCcy(), s.quoteCcy(),
        s.maxLeverage(), plain(s.minLots()), plain(s.maxLots()), plain(s.lotStep()), plain(s.feeRate()), plain(s.maintenanceMarginRate()), s.hot(),
        s.openPaused() || deviationPaused, open, tradable, defaultOrderMode == null ? null : defaultOrderMode.toLowerCase(java.util.Locale.ROOT));
  }

  static QuoteView quote(QuoteBook.Entry e, SymbolSpec s, MarketApi market) {
    int d = s.digits();
    String usd = market.toUsdRate(s.quoteCcy()).map(Views::plain).orElse(null);
    return new QuoteView(s.code(), price(e.quote().bid(), d), price(e.quote().ask(), d), price(e.dayOpen(), d), price(e.dayHigh(), d), price(e.dayLow(), d), usd,
        e.quote().time().toString());
  }

  static KlineView kline(Message.Bar b, int digits) {
    return new KlineView(b.time(), price(b.open(), digits), price(b.high(), digits), price(b.low(), digits), price(b.close(), digits), String.valueOf(b.ticks()));
  }

  static TickView tick(RecentTicks.Tick t, int digits) {
    return new TickView(t.time().toEpochMilli(), price(t.bid(), digits), price(t.ask(), digits));
  }

  static boolean open(MarketApi market, String code) {
    return market.isTradingOpen(code, Instant.now());
  }
}
