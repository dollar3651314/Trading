package app.trading.trading.order;

/**
 * 下单请求，字段和客户端 PlaceOrderRequest 一致。数字用字符串传，避免浮点误差。
 *
 * @param type market / limit
 * @param side buy / sell
 * @param clientOrderId 客户端生成的幂等键：同一次提交重试时不变，重复提交只下一次单
 * @param mode 12/01：lots（默认，按手数）/ amount（按金额：客户填本金 margin 和手数 lots，倍数、强平价由服务端算，leverage 不看）
 * @param margin 按金额的本金（USDT，最多 2 位小数）
 */
record PlaceOrder(String symbol, String type, String side, String lots, Integer leverage, String limitPrice, String takeProfit,
    String stopLoss, String clientOrderId, String mode, String margin) {

  /** 按手数（以前的请求）：mode、margin 为空 */
  PlaceOrder(String symbol, String type, String side, String lots, Integer leverage, String limitPrice, String takeProfit, String stopLoss, String clientOrderId) {
    this(symbol, type, side, lots, leverage, limitPrice, takeProfit, stopLoss, clientOrderId, null, null);
  }

  /** 12/01：mode = amount（大小写都认）是按金额 */
  boolean amount() {
    return mode != null && "amount".equalsIgnoreCase(mode.strip());
  }

  /**
   * 下单结果。
   *
   * @param kind filled（市价成交）/ pending（限价挂单）
   * @param price 成交价，只有 filled 有
   */
  record Result(String kind, String id, String price) {}
}
