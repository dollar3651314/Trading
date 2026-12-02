package app.trading.trading.order;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** trading_order 一行（MyBatis 直接读写字段）。 */
class OrderRow {
  Long id;
  /** 对外编号（雪花 ID；V22 之前的旧数据等于 id）。接口里的订单号都是它 */
  Long publicNo;
  long userId;
  String clientOrderId;
  /** 下单时的客户端 IP（V54，风控配对用；只写不读进客户接口） */
  String clientIp;
  String symbol;
  String orderType;
  String side;
  BigDecimal lots;
  /** 杠杆（倍数）：按手数是客户选的整数，按金额 = 名义价值 ÷ 本金（两位小数，V53） */
  BigDecimal leverage;
  /** 下单方式 LOTS / AMOUNT（V53） */
  String orderMode = "LOTS";
  /** 按金额：客户填的本金（= 持仓的保证金）；按手数为空 */
  BigDecimal marginAmount;
  BigDecimal limitPrice;
  BigDecimal takeProfit;
  BigDecimal stopLoss;
  BigDecimal frozenAmount;
  BigDecimal notionalUsd;
  String status;
  BigDecimal fillPrice;
  Long positionId;
  int revision;
  LocalDateTime createdAt;
}
