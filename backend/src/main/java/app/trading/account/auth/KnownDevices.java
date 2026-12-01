package app.trading.account.auth;

import app.trading.notification.api.NotifyApi;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 新设备提醒（12/01 Amos 选 A + D，加固 A）：客户可以在 Telegram 以外的浏览器里用网页以后，从机器人进网页<b>新建会话</b>时，
 * 这个客户没见过这个设备就在机器人里提醒一次（模板 LOGIN_NEW_DEVICE，按钮「不是我，冻结提现」「退出所有网页会话」）；见过的设备不再提醒
 * （Amos 不要以前那种每次都发的"刚在浏览器里登录"）。
 * <p><b>为什么用设备 Cookie、不用 User-Agent 的平台 + 浏览器种类</b>：要防的是"别人拿到 60 秒链接、在他自己的设备上先打开"。
 * 按 User-Agent 分，攻击者和客户都是 iPhone · Safari 时认成同一台，不提醒（漏报）；设备 Cookie 是这个浏览器里的随机值，
 * 攻击者的浏览器里没有，一定提醒。代价：客户清了 Cookie、用无痕窗口、Telegram 内置浏览器和 Safari 各算一台，会多提醒一次（误报，可以接受）。
 * Cookie 只存随机值（库里存 SHA-256），HttpOnly、SameSite=Lax、只发给 /api/tg（建会话的两个接口），400 天。
 * <p>不提醒的两种情况（避免上线时、开户时每个人都收到一条）：①这个浏览器里带着这个客户以前的会话 Cookie（有效、过期、作废的都算）——就是他自己用过的浏览器；
 * ②这是这个客户的第一个会话（刚开户第一次进网页）。两种都照样记下设备。
 * 安全事件和「退出所有网页会话」时清空这个客户的已知设备（{@link SessionService#forgetDevices}，V51），之后每台设备再进都提醒一次，
 * 并且第 ① 条不再适用。
 * 应急登录（EmergencyLogin）另有安全提醒，不走这里；浏览器里已有同一客户的有效会话时一次性链接沿用旧会话，不算新建。
 */
@Service
class KnownDevices {

  private static final Logger log = LoggerFactory.getLogger(KnownDevices.class);
  static final String COOKIE = "fx_device";
  /** 浏览器允许的最长 Cookie 有效期（Chrome 400 天） */
  static final Duration COOKIE_AGE = Duration.ofDays(400);
  static final String TEMPLATE = "LOGIN_NEW_DEVICE";
  private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{32,64}");
  private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
  /** 设备 Cookie 认不出时，多少天内见过"同样的系统 · 浏览器 + IP 段"算见过 */
  static final int SIMILAR_DAYS = 30;

  /** cookie：要写回浏览器的设备 Cookie 值（每次都写，顺带续期）；notified：这次发了提醒 */
  record Seen(String cookie, boolean notified) {}

  private final AuthMapper mapper;
  private final NotifyApi notify;
  private final AuthProperties props;
  private final Clock clock;

  KnownDevices(AuthMapper mapper, NotifyApi notify, AuthProperties props, Clock clock) {
    this.mapper = mapper;
    this.notify = notify;
    this.props = props;
    this.clock = clock;
  }

  /**
   * 从机器人进网页新建了会话（或沿用了旧会话：newSession=false，只记设备、不提醒）。
   *
   * @param deviceCookie 浏览器带来的设备 Cookie（没有、格式不对时发一个新的）
   * @param priorSession 浏览器带来的会话 Cookie（建这次会话之前的；没有为 null）
   */
  @Transactional
  Seen sessionCreated(long userId, boolean newSession, String deviceCookie, String priorSession, String ip, String userAgent) {
    return sessionCreated(userId, newSession, deviceCookie, priorSession, ip, userAgent, null);
  }

  /** 设备编号格式（随机 32 字节的 URL 安全 Base64，网页 localStorage 里的也是这个格式） */
  static boolean valid(String id) {
    return id != null && TOKEN.matcher(id).matches();
  }

  /** source：诊断日志里写设备编号从哪来（请求体 / Cookie），不写值 */
  @Transactional
  Seen sessionCreated(long userId, boolean newSession, String deviceCookie, String priorSession, String ip, String userAgent, String source) {
    boolean cookieOk = deviceCookie != null && TOKEN.matcher(deviceCookie).matches();
    String token = cookieOk ? deviceCookie : Secrets.newToken();
    String hash = Secrets.sha256(token);
    String label = TelegramWebLogin.device(userAgent);
    String ipPrefix = TelegramWebLogin.maskIp(ip);
    // 诊断（12/01 生产：每次都提醒）：只记有没有、对不对得上，不记 Cookie 的值
    String cookieState = source != null ? source : deviceCookie == null ? "无" : cookieOk ? "有" : "格式不对";
    if (mapper.touchKnownDevice(userId, hash, ipPrefix) == 1) {
      log.info("新设备判断 客户 {}：设备认出（{}；{}）", userId, cookieState, label);
      return new Seen(token, false);
    }
    // 12/01：设备 Cookie 认不出时退一步——最近 30 天见过同样"系统 · 浏览器 + IP 段"的设备，当作见过（V52）
    boolean similar = mapper.countSimilarDevices(userId, label, ipPrefix, SIMILAR_DAYS) > 0;
    if (mapper.insertKnownDevice(userId, hash, label, ipPrefix) != 1) return new Seen(token, false); // 同时两个请求：另一个已经记下（也由它决定提不提醒）
    Long prior = priorSession == null || priorSession.isBlank() ? null : mapper.sessionUserId(Secrets.sha256(priorSession));
    String priorState = priorSession == null || priorSession.isBlank() ? "无" : prior == null ? "库里没有" : prior == userId ? "本人" : "别人";
    String why = !newSession ? "沿用旧会话" : similar ? "同样的系统、浏览器和 IP 段见过" : null;
    // 带着自己以前的会话 Cookie 不提醒——只在已知设备从没清空过时（上线时的过渡）。清空过（安全事件、退出所有网页会话）以后，
    // 攻击者以前登录过的浏览器也带着这个客户的旧会话 Cookie，只认设备 Cookie（V51）
    if (why == null && prior != null && prior == userId && !mapper.knownDevicesReset(userId)) why = "带着本人以前的会话 Cookie";
    if (why == null && mapper.countUserSessions(userId) <= 1) why = "开户后第一次";
    log.info("新设备判断 客户 {}：设备编号 {}，会话 Cookie {}，{}（{}，{}）", userId, cookieState, priorState, why == null ? "提醒" : "不提醒：" + why, label,
        ipPrefix);
    if (why != null) return new Seen(token, false);
    notify.toUser(userId, TEMPLATE, Map.of("device", label, "ip", ipPrefix,
        "at", LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).format(TIME)));
    return new Seen(token, true);
  }

  /** 设备 Cookie：HttpOnly（脚本读不到）、SameSite=Lax（从 Telegram 打开链接时也带上）、只发给 /api/tg */
  String cookie(String value) {
    return ResponseCookie.from(COOKIE, value).httpOnly(true).secure(props.cookieSecure()).sameSite("Lax").path("/api/tg").maxAge(COOKIE_AGE).build().toString();
  }
}
