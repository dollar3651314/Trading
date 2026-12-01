package app.trading.market.admin;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 后台的品种、时段、休市日维护（market_* 表）。只有 market 模块使用。 */
@Mapper
interface MarketAdminMapper {

  class SymbolRow {
    String code;
    String nameZh;
    String nameEn;
    String category;
    /** 11/30（V48）：交易时段的时区 */
    String sessionTz;
    int digits;
    BigDecimal contractSize;
    String unit;
    String baseCcy;
    String quoteCcy;
    int maxLeverage;
    BigDecimal minLots;
    BigDecimal maxLots;
    BigDecimal lotStep;
    BigDecimal feeRate;
    BigDecimal maintenanceMarginRate;
    BigDecimal markup;
    /** 模拟起始价（v2 补充，V23）：只在模拟报价源下使用；没填为空 */
    BigDecimal simStartPrice;
    BigDecimal swapLong;
    BigDecimal swapShort;
    boolean hot;
    boolean openPaused;
    int sortOrder;
    boolean enabled;
    LocalDateTime updatedAt;
    /** 默认下单方式（V53）：LOTS / AMOUNT，空 = 跟全局 */
    String defaultOrderMode;
  }

  class HolidayRow {
    Long id;
    String symbol;
    LocalDate tradeDate;
    String reason;
  }

  class SessionRow {
    String symbol;
    int dayOfWeek;
    int openMinute;
    int closeMinute;
  }

  List<SymbolRow> symbols();

  SymbolRow symbol(@Param("code") String code);

  void updateSymbol(SymbolRow r);

  /** 代码是否已存在（含停用的），新增品种时检查（v2 E3） */
  long codeCount(@Param("code") String code);

  int maxSortOrder();

  void insertSymbol(SymbolRow r);

  void insertSession(@Param("symbol") String symbol, @Param("day") int day, @Param("open") int open, @Param("close") int close);

  void setEnabled(@Param("code") String code, @Param("enabled") boolean enabled);

  List<SessionRow> sessions();

  /** 11/30（V48）：品种 → 交易时段的时区 */
  List<java.util.Map<String, Object>> sessionZones();

  List<HolidayRow> holidays(@Param("from") LocalDate from);

  HolidayRow holiday(@Param("id") long id);

  HolidayRow holidayOf(@Param("symbol") String symbol, @Param("date") LocalDate date);

  void insertHoliday(HolidayRow r);

  void deleteHoliday(@Param("id") long id);
}
