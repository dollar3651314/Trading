package app.trading.wallet.withdraw;

import java.time.LocalDateTime;

/** wallet_whitelist 一行。 */
class WhitelistRow {
  Long id;
  /** 公开编号 W-xxxx（V46）：客户接口只用它 */
  String publicCode;
  long userId;
  String network;
  String address;
  String addressKey;
  String label;
  LocalDateTime activeAt;
  LocalDateTime createdAt;
}
