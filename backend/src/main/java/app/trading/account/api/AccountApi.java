package app.trading.account.api;

import java.time.LocalDateTime;
import java.util.Optional;

/** account 模块对其他模块开放的操作（后台 S16、提现 S13 使用）。 */
public interface AccountApi {

  /** 冻结：状态改为 FROZEN，立即作废该用户的所有登录（AC-04）。 */
  void freeze(long userId);

  /** 解冻：状态改回 ACTIVE；之前的登录不会恢复，需要重新登录。 */
  void unfreeze(long userId);

  /** 用户状态；用户不存在时抛 {@code BizException("USER_NOT_FOUND")}。 */
  UserStatus status(long userId);

  /**
   * 绑定的邮箱（通知模块发邮件时用）；<b>纯 Telegram 客户（机器人里开户）没有邮箱，为空</b>（TG 机器人第 1 批，技术方案 07 页第 2b 节）。
   * 用户不存在时抛 {@code BizException("USER_NOT_FOUND")}。
   */
  Optional<String> email(long userId);

  /** 注册时间（UTC）；用户不存在时抛 {@code BizException("USER_NOT_FOUND")}。提现自动审批 R7 用。 */
  LocalDateTime registeredAt(long userId);

  /**
   * 时间在 (since, 现在] 里最近的一条安全事件（改密码、重置密码、改邮箱、冻结、解冻）；没有时为空。正好在 since 的不算（提现自动审批 R6 的边界）。
   */
  Optional<SecurityEvent> lastSecurityEventSince(long userId, LocalDateTime since);

  /** 时间在 (since, 现在] 里的全部安全事件，最新的在前（TG 提现规则：24 小时内有任何安全事件、48 小时内重设过提现密码都不能提，第 4 批） */
  java.util.List<SecurityEvent> securityEventsSince(long userId, LocalDateTime since);

  /** 当前 KYC 状态。只在提现前要求 APPROVED（需求 4.1-6）。 */
  KycStatus kycStatus(long userId);

  /**
   * 对外客户号（V45，8 位随机、不连续）：<b>客户看得到的地方一律用它，不用顺序的内部 ID</b>（C128；11/30 Amos 生产反馈"暴露平台用户数"）。
   * 还没有时当场补一个。
   */
  String customerCode(long userId);

  /** 按客户输入的对外客户号找内部 ID（不分大小写、忽略空格横线和 #；格式不对、没有这个客户号、纯数字的内部 ID 都为空） */
  Optional<Long> userIdByCustomerCode(String code);

  /** 审核通过：只能审核"审核中"的申请；通过后个人资料锁定，并通知客户。 */
  void approveKyc(long applicationId, long reviewerId);

  /** 驳回：必须填原因（AC-05），客户可以重新提交。 */
  void rejectKyc(long applicationId, long reviewerId, String reason);
}
