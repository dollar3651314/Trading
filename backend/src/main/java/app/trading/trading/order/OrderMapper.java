package app.trading.trading.order;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 订单和持仓的 SQL，见 resources/mapper/trading/OrderMapper.xml。 */
@Mapper
interface OrderMapper {

  OrderRow findByClientId(@Param("userId") long userId, @Param("clientOrderId") String clientOrderId);

  OrderRow lockPending(@Param("userId") long userId, @Param("id") long id);

  List<OrderRow> pendingOrders(@Param("userId") long userId);

  List<PositionRow> openPositions(@Param("userId") long userId);

  int insertOrder(OrderRow row);

  int markFilled(@Param("id") long id, @Param("fillPrice") java.math.BigDecimal fillPrice, @Param("positionId") long positionId);

  int markCancelled(@Param("id") long id);

  int insertPosition(PositionRow row);

  int updatePending(@Param("id") long id, @Param("limitPrice") java.math.BigDecimal limitPrice, @Param("lots") java.math.BigDecimal lots,
      @Param("takeProfit") java.math.BigDecimal takeProfit, @Param("stopLoss") java.math.BigDecimal stopLoss,
      @Param("frozenAmount") java.math.BigDecimal frozenAmount, @Param("notionalUsd") java.math.BigDecimal notionalUsd, @Param("revision") int revision);

  PositionRow lockOpenPosition(@Param("userId") long userId, @Param("id") long id);

  /** shortfall：穿仓金额（V54，亏损超过保证金被封顶的部分，正数）；没有穿仓传空 */
  int closePosition(@Param("id") long id, @Param("closePrice") java.math.BigDecimal closePrice, @Param("pnl") java.math.BigDecimal pnl,
      @Param("reason") String reason, @Param("shortfall") java.math.BigDecimal shortfall);

  /** 部分平仓（V32）：插入拆出来的那一行（opened_at 用原持仓的） */
  int insertSplit(PositionRow row);

  /** 部分平仓（V32）：原持仓减去平掉的部分 */
  int shrinkPosition(@Param("id") long id, @Param("lots") java.math.BigDecimal lots, @Param("margin") java.math.BigDecimal margin,
      @Param("fee") java.math.BigDecimal fee, @Param("swapTotal") java.math.BigDecimal swapTotal, @Param("notionalUsd") java.math.BigDecimal notionalUsd,
      @Param("liquidationPrice") java.math.BigDecimal liquidationPrice);

  /** 这个持仓最大的隔夜费记录号，没有时为 0 */
  long maxSwapId(@Param("positionId") long positionId);

  /** 原持仓在拆分之前（记录号 ≤ seq）是否已经结算过 date 这个结算日 */
  boolean settledBeforeSplit(@Param("parentId") long parentId, @Param("date") java.time.LocalDate date, @Param("seq") long seq);

  int updateTpSl(@Param("id") long id, @Param("takeProfit") java.math.BigDecimal takeProfit, @Param("stopLoss") java.math.BigDecimal stopLoss);

  /** 追加保证金；leverage：按金额的倍数跟着重算，按手数传原值 */
  int updateMargin(@Param("id") long id, @Param("margin") java.math.BigDecimal margin, @Param("liquidationPrice") java.math.BigDecimal liquidationPrice,
      @Param("leverage") java.math.BigDecimal leverage);

  /** 已平仓的持仓和已撤销的挂单，按时间倒序 */
  List<HistoryRow> history(@Param("userId") long userId, @Param("offset") int offset, @Param("limit") int limit);

  long countHistory(@Param("userId") long userId);

  /** 结算日 date（时点 at）还没结算隔夜费的持仓：at 之前开仓，at 时还持有（现在仍持有或 at 之后才平仓），品种在 symbols 里 */
  List<PositionRow> swapDue(@Param("date") java.time.LocalDate date, @Param("at") java.time.LocalDateTime at, @Param("symbols") List<String> symbols);

  /** 锁住持仓（不管是否已平仓），结算隔夜费用 */
  PositionRow lockPosition(@Param("id") long id);

  /** 写结算记录；同一持仓同一结算日已经有了就不写，返回 0 */
  int insertSwap(@Param("positionId") long positionId, @Param("userId") long userId, @Param("symbol") String symbol, @Param("date") java.time.LocalDate date,
      @Param("at") java.time.LocalDateTime at, @Param("rate") java.math.BigDecimal rate, @Param("price") java.math.BigDecimal price,
      @Param("usdRate") java.math.BigDecimal usdRate, @Param("amount") java.math.BigDecimal amount);

  /** 隔夜费入账后更新持仓：保证金、强平价（扣费时）和累计隔夜费 */
  int applySwap(@Param("id") long id, @Param("margin") java.math.BigDecimal margin, @Param("liquidationPrice") java.math.BigDecimal liquidationPrice,
      @Param("amount") java.math.BigDecimal amount);

  /** 按品种汇总持仓（风控算敞口） */
  List<app.trading.trading.api.ExposureApi.SymbolLots> openLots();

  /** 这个价格下会成交的挂单：买单 限价 ≥ ask，卖单 限价 ≤ bid */
  List<OrderRow> triggeredOrders(@Param("symbol") String symbol, @Param("bid") java.math.BigDecimal bid, @Param("ask") java.math.BigDecimal ask);

  /** 这个价格下触及强平价、止损或止盈的持仓：多单看 bid，空单看 ask */
  List<PositionRow> triggeredPositions(@Param("symbol") String symbol, @Param("bid") java.math.BigDecimal bid, @Param("ask") java.math.BigDecimal ask);

  /** 有持仓的客户（追保检查用） */
  List<Long> usersWithOpenPositions();

  MarginCallMonitor.State marginCallState(@Param("userId") long userId);

  void saveMarginCallState(@Param("userId") long userId, @Param("below") boolean below, @Param("notified") boolean notified,
      @Param("lastNotifiedAt") LocalDateTime lastNotifiedAt, @Param("now") LocalDateTime now);

  /** 没有持仓的客户恢复为"在线上" */
  int clearMarginCallWithoutPositions(@Param("now") LocalDateTime now);

  /** 后台：余额流水（trading_ledger） */
  class LedgerRow {
    long id;
    /** 公开编号 L-xxxx（V46）：客户接口只给它 */
    String publicCode;
    String entryType;
    java.math.BigDecimal amount;
    java.math.BigDecimal valueAfter;
    String bizType;
    String bizId;
    LocalDateTime createdAt;
  }

  /** 后台：按用户的金额或个数 */
  class UserAmount {
    long userId;
    java.math.BigDecimal amount;
  }

  // ---------- 12/01 按金额的风控（V54，后台风控页，客户看不到） ----------

  /** 穿仓合计的一组：key 是日期（yyyy-MM-dd，UTC）、品种代码或客户号 */
  class ShortfallGroup {
    String key;
    java.math.BigDecimal amount;
    long count;
  }

  /** since 起的穿仓合计；symbol 为空 = 全部品种；amountOnly = 只算按金额的持仓（自动暂停用） */
  java.math.BigDecimal shortfallSince(@Param("since") LocalDateTime since, @Param("symbol") String symbol, @Param("amountOnly") boolean amountOnly);

  /** since 起按天（UTC）、按品种、按客户的穿仓合计；by：day / symbol / user，按金额从大到小，最多 limit 组 */
  List<ShortfallGroup> shortfallGroups(@Param("since") LocalDateTime since, @Param("by") String by, @Param("limit") int limit);

  /** 对敲配对的一对候选（V54）：同品种、反方向、不同客户的两笔按金额开仓，a 先开 */
  class AmountPairRow {
    String symbol;
    long aNo;
    long aUser;
    String aSide;
    java.math.BigDecimal aNotional;
    java.math.BigDecimal aMargin;
    LocalDateTime aOpenedAt;
    String aIp;
    long bNo;
    long bUser;
    String bSide;
    java.math.BigDecimal bNotional;
    java.math.BigDecimal bMargin;
    LocalDateTime bOpenedAt;
    String bIp;
  }

  /** 先开的在 from 以后、相隔不超过 windowSeconds；userId 不为空时至少一边是这个客户；后开的新的在前，最多 limit 对 */
  List<AmountPairRow> amountPairs(@Param("from") LocalDateTime from, @Param("windowSeconds") long windowSeconds, @Param("userId") Long userId,
      @Param("limit") int limit);

  List<LedgerRow> balanceLedger(@Param("userId") long userId, @Param("limit") int limit);

  List<UserAmount> balances(@Param("ids") java.util.Collection<Long> ids);

  List<UserAmount> openPositionCounts(@Param("ids") java.util.Collection<Long> ids);

  /** 后台（S16c）：订单和它的手续费（成交了才有） */
  class AdminOrderRow {
    long id;
    long publicNo;
    long userId;
    String symbol;
    String orderType;
    String side;
    java.math.BigDecimal lots;
    java.math.BigDecimal leverage;
    String orderMode;
    java.math.BigDecimal limitPrice;
    java.math.BigDecimal fillPrice;
    java.math.BigDecimal takeProfit;
    java.math.BigDecimal stopLoss;
    java.math.BigDecimal frozenAmount;
    java.math.BigDecimal fee;
    String status;
    LocalDateTime createdAt;
  }

  /** userIds 和 no（对外编号）是"或"：后台搜索框输入数字时两者都可能；都为空时不筛选 */
  List<AdminOrderRow> adminOrders(@Param("symbol") String symbol, @Param("side") String side, @Param("status") String status,
      @Param("userIds") java.util.Collection<Long> userIds, @Param("no") Long no, @Param("offset") int offset, @Param("limit") int limit);

  long countAdminOrders(@Param("symbol") String symbol, @Param("side") String side, @Param("status") String status,
      @Param("userIds") java.util.Collection<Long> userIds, @Param("no") Long no);

  List<PositionRow> adminPositions(@Param("symbol") String symbol, @Param("side") String side, @Param("userIds") java.util.Collection<Long> userIds,
      @Param("no") Long no, @Param("offset") int offset, @Param("limit") int limit);

  long countAdminPositions(@Param("symbol") String symbol, @Param("side") String side, @Param("userIds") java.util.Collection<Long> userIds,
      @Param("no") Long no);

  /** 后台已平仓记录（V32）：带原持仓的对外编号 parentNo；no 也匹配原持仓的编号 */
  List<PositionRow> adminClosedPositions(@Param("symbol") String symbol, @Param("side") String side, @Param("userIds") java.util.Collection<Long> userIds,
      @Param("no") Long no, @Param("offset") int offset, @Param("limit") int limit);

  long countAdminClosedPositions(@Param("symbol") String symbol, @Param("side") String side, @Param("userIds") java.util.Collection<Long> userIds,
      @Param("no") Long no);

  /** 对外编号 → 内部 id；userId 不为空时只认这个客户的。没有时为 null */
  Long positionIdByNo(@Param("userId") Long userId, @Param("no") long no);

  Long orderIdByNo(@Param("userId") Long userId, @Param("no") long no);

  PositionRow positionById(@Param("id") long id);

  OrderRow orderById(@Param("id") long id);

  /** 某个品种还在用的：持仓数 + 挂单数 */
  long openUsage(@Param("symbol") String symbol);

  long openPositionTotal();

  /** 从 since 起某种账本类型在余额上的合计（所有客户） */
  java.math.BigDecimal ledgerTotalSince(@Param("type") String type, @Param("since") LocalDateTime since);

  /** 客户端资金流水（S17 补充）：只看余额的变动，按类型和时间筛选 */
  List<LedgerRow> userLedger(@Param("userId") long userId, @Param("types") java.util.Collection<String> types, @Param("since") LocalDateTime since,
      @Param("offset") int offset, @Param("limit") int limit);

  long countUserLedger(@Param("userId") long userId, @Param("types") java.util.Collection<String> types, @Param("since") LocalDateTime since);

  /** 流水的备注（取里面的品种或网络） */
  class LedgerRemark {
    long id;
    String remark;
  }

  List<LedgerRemark> ledgerRemarks(@Param("ids") java.util.Collection<Long> ids);
}
