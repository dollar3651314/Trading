package app.trading.account.api;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 后台查看客户和 KYC（S16b）。只读；冻结、审核走 {@link AccountApi}。 */
public interface CustomerAdminApi {

  /** 一页结果 */
  record Page<T>(List<T> items, long total) {}

  /**
   * 客户摘要。
   *
   * @param status ACTIVE / FROZEN
   * @param kycStatus NONE / PENDING / APPROVED / REJECTED
   * @param email 机器人开户的客户（纯 Telegram）为空
   * @param telegramId 有 TG 账户的客户的 Telegram 用户编号（没有为空）；telegramUsername 是 TG 用户名（只用来显示，可能为空）
   */
  record Customer(long id, String email, String name, String nationality, String status, String kycStatus, LocalDateTime registeredAt,
      LocalDateTime lastLoginAt, Long telegramId, String telegramUsername, String customerCode) {}

  /**
   * 客户详情：资料、最近一次 KYC、最近一次登录的 IP（v2 E6，取最近一个登录会话的 IP；从没登录过为空）。
   */
  record CustomerDetail(Customer customer, String firstName, String middleName, String lastName, LocalDate birthDate, String frozenReason,
      String docType, String docNumber, LocalDateTime kycReviewedAt, String kycRejectReason, String lastLoginIp, LocalDateTime lastLoginIpAt) {}

  /** 后台编辑客户资料（v2 E1）：只有这 5 项；邮箱、状态不在这里改。birthDate 是 YYYY-MM-DD */
  record ProfileEdit(String firstName, String middleName, String lastName, String birthDate, String nationality) {}

  /** KYC 申请；status PENDING / APPROVED / REJECTED，docType ID_CARD / PASSPORT */
  record KycApplication(long id, long userId, String name, String email, String nationality, LocalDate birthDate, String docType, String docNumber,
      String status, LocalDateTime submittedAt, Long reviewerId, LocalDateTime reviewedAt, String rejectReason) {}

  /** 证件照片 */
  record Image(byte[] content, String contentType) {}

  /** keyword 匹配邮箱、姓名、内部客户 ID、对外客户号（customerCode，11/30）、TG 用户名、TG 用户编号；status、kycStatus 为空表示不筛选 */
  Page<Customer> customers(String keyword, String status, String kycStatus, int offset, int limit);

  Optional<CustomerDetail> customer(long id);

  /** 按客户号批量取摘要（后台列表显示客户名） */
  Map<Long, Customer> customers(Collection<Long> ids);

  /** 按邮箱、姓名、客户号找客户的客户号，最多 limit 个（后台各列表按客户搜索时用） */
  List<Long> search(String keyword, int limit);

  /** 冻结（填原因）或解冻；冻结后该客户所有登录立即失效（AC-04） */
  void setFrozen(long userId, boolean frozen, String reason);

  /**
   * 后台编辑客户资料（v2 E1）。校验规则和客户端注册一致（{@code web/client/src/lib/validators.ts} 的 validateProfile），
   * 字段错误一次全部返回；KYC 已通过的客户也允许改（由后台标出，和证件可能不一致）。
   *
   * @return 改之前的资料
   */
  ProfileEdit updateProfile(long userId, ProfileEdit edit);

  Page<KycApplication> kycApplications(String status, String keyword, int offset, int limit);

  Optional<KycApplication> kycApplication(long id);

  /** side：front / back / selfie */
  Optional<Image> kycImage(long applicationId, String side);

  long pendingKyc();

  /** 仪表盘（S16c）：从 since 起注册的客户数 */
  long registeredSince(java.time.LocalDateTime since);

  /** 仪表盘：从 since 起有活动的客户数（登录会话在这段时间里有请求） */
  long activeSince(java.time.LocalDateTime since);

  /**
   * 12/01 按金额的对敲配对（后台风控页、提现审核页）：每个客户已通过的 KYC 证件（"证件类型:证件号"，号码去掉空格、转大写），没有通过的不在结果里。
   * 只用来比较两个客户是不是同一个人，不显示。
   */
  Map<Long, String> approvedDocs(Collection<Long> userIds);

  /** 对敲配对：每个客户用过的网页设备（设备 Cookie 的 SHA-256，account_known_device；安全事件后会清空），没有的不在结果里。只用来比较，不显示 */
  Map<Long, java.util.Set<String>> deviceHashes(Collection<Long> userIds);
}
