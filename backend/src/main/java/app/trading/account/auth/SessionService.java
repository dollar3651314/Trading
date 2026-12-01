package app.trading.account.auth;

import app.trading.account.auth.Rows.SessionRow;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 登录会话：浏览器里是 HttpOnly Cookie 中的随机令牌，库里只存哈希。
 * 每次请求都查库，作废（登出、改密、重置、冻结）立即生效（AC-03、AC-04 要求 5 秒内）。
 * 网页会话 72 小时没有访问就过期；机器人会话（TG 机器人第 2 批，从机器人一键登录）闲置 30 分钟过期、最长 12 小时。
 * 有访问时每分钟最多续期一次。两种会话在同一张表，冻结、改密等作废时一起作废。
 */
@Service
class SessionService {

  private final AuthMapper mapper;
  private final AuthProperties props;

  SessionService(AuthMapper mapper, AuthProperties props) {
    this.mapper = mapper;
    this.props = props;
  }

  /** 新建会话，返回令牌原值（只在这里出现一次，写进 Cookie） */
  @Transactional
  String create(long userId, String ip, String userAgent) {
    String token = Secrets.newToken();
    mapper.insertSession(userId, Secrets.sha256(token), ip, truncate(userAgent, 255), props.sessionTtlHours());
    return token;
  }

  /** 新建机器人会话（从机器人一键登录），返回令牌原值 */
  @Transactional
  String createBot(long userId, String ip, String userAgent) {
    String token = Secrets.newToken();
    mapper.insertBotSession(userId, Secrets.sha256(token), ip, truncate(userAgent, 255), props.botSessionTtl().toDays());
    return token;
  }

  /** 新建应急登录会话（第 5 批：应急开关下用 Telegram 登录网页），和网页会话一样的有效期；开关关上就失效 */
  @Transactional
  String createEmergency(long userId, String ip, String userAgent) {
    String token = Secrets.newToken();
    mapper.insertEmergencySession(userId, Secrets.sha256(token), ip, truncate(userAgent, 255), props.sessionTtlHours());
    return token;
  }

  /** 有效时返回用户 ID，否则返回 null */
  @Transactional
  Long resolve(String token) {
    SessionRow s = resolveSession(token);
    return s == null ? null : s.userId();
  }

  /** 有效时返回会话（用户 ID、种类 WEB / BOT），否则返回 null；顺带续期 */
  @Transactional
  SessionRow resolveSession(String token) {
    return resolveSession(token, null, false);
  }

  /**
   * 同上；checkDevice 时 BOT 会话做粗略的设备绑定（#48、#49 审查跟进）：建会话时看得出平台大类（iOS / 安卓 / Windows / Apple 桌面 / Linux）的，
   * 这次请求的平台大类明显不同（例如 iPhone 建的会话拿到 Windows 上用），或者这次没有 User-Agent、认不出平台，就作废这个会话（原因 DEVICE），回 401。
   * Telegram、系统版本号变了不算；建会话时就看不出平台的不做这个检查。iPad 和 Mac 算同一类（iPad 的浏览器经常说自己是 Mac）。
   * <p><b>这只是额外的一层</b>：只看 User-Agent，照抄受害者的 User-Agent 就能绕过；它防的是会话 Cookie 被原样拿到另一类设备上用。
   * 真正的保护是提现密码、白名单 24 小时生效、每笔人工审核、安全事件作废会话。
   */
  @Transactional
  SessionRow resolveSession(String token, String userAgent, boolean checkDevice) {
    if (token == null || token.isBlank()) return null;
    SessionRow s = mapper.findActiveSession(Secrets.sha256(token));
    if (s == null) return null;
    if (checkDevice && "BOT".equals(s.kind()) && platformChanged(s.userAgent(), userAgent)) {
      mapper.revokeSessionWithReason(Secrets.sha256(token), "DEVICE");
      return null;
    }
    if (s.idleSeconds() >= 60) mapper.extendSession(s.id(), props.sessionTtlHours(), props.botSessionTtl().toDays());
    return s;
  }

  @Transactional
  void revoke(String token) {
    if (token != null && !token.isBlank()) mapper.revokeSession(Secrets.sha256(token));
  }

  /**
   * 安全事件作废全部会话（验收反馈 1b）：记下原因 SECURITY。之后网页再拿旧会话来，返回 401 {@code SECURITY_LOGOUT}，
   * 网页据此去"回机器人重新授权"的提示页，而不是普通的登录页 / 提示页
   */
  @Transactional
  void revokeAllForSecurity(long userId) {
    mapper.revokeUserSessionsWithReason(userId, "SECURITY");
    forgetDevices(userId, "SECURITY");
  }

  /**
   * 12/01 PR #75 跟进：清空客户的已知设备（{@link KnownDevices}），之后任何设备从机器人进网页都会重新提醒一次。
   * 凡是走 {@link #revokeAllForSecurity} 的安全事件（换绑、解除关联、找回 / 重设提现密码完成、改提现密码、应急登录等）、「退出所有网页会话」和冻结账户（{@link AuthService#freeze}）时调用；改登录密码不清（邮箱登录关着）
   */
  @Transactional
  void forgetDevices(long userId, String reason) {
    mapper.deleteKnownDevices(userId);
    mapper.upsertKnownDeviceReset(userId, reason);
  }

  /** 作废这个客户的全部会话并记原因（12/01：「退出所有网页会话」记 LOGOUT_ALL） */
  @Transactional
  void revokeAllWithReason(long userId, String reason) {
    mapper.revokeUserSessionsWithReason(userId, reason);
  }

  /** 这个令牌的会话是因为什么作废的（没作废、不存在为 null） */
  String revokeReason(String token) {
    if (token == null || token.isBlank()) return null;
    return mapper.sessionRevokeReason(Secrets.sha256(token));
  }

  /** 作废该用户的所有会话；keepToken 不为空时保留这一个（修改密码时保留当前设备） */
  @Transactional
  void revokeAll(long userId, String keepToken) {
    mapper.revokeUserSessions(userId, keepToken == null ? null : Secrets.sha256(keepToken));
  }

  /** 平台大类：IOS / ANDROID / WINDOWS / APPLE_DESKTOP / LINUX；看不出来为 null。iPad 归到 APPLE_DESKTOP（和 Mac 同一类） */
  static String platform(String ua) {
    if (ua == null || ua.isBlank()) return null;
    if (ua.contains("iPad")) return "APPLE_DESKTOP";
    if (ua.contains("iPhone") || ua.contains("iPod")) return "IOS";
    if (ua.contains("Android")) return "ANDROID";
    if (ua.contains("Windows")) return "WINDOWS";
    if (ua.contains("Macintosh") || ua.contains("Mac OS X")) return "APPLE_DESKTOP";
    if (ua.contains("Linux") || ua.contains("X11")) return "LINUX";
    return null;
  }

  /**
   * 建会话时看得出平台、这次不是同一类（包括这次没有 User-Agent 或认不出平台）才算变了；建会话时就看不出平台的一律不算（#49 审查）。
   * 只是额外的一层：照抄受害者的 User-Agent 就能绕过
   */
  static boolean platformChanged(String before, String now) {
    String a = platform(before);
    if (a == null) return false;
    return !a.equals(platform(now));
  }

  private static String truncate(String s, int max) {
    return s == null || s.length() <= max ? s : s.substring(0, max);
  }
}
