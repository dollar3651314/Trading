package app.trading.notification.api;

/**
 * 通知模块把 Telegram 提醒交出去的接口（TG 机器人第 1 批，技术方案 05 页第 2 节："通知模块通过一个接口把消息交出去"）。
 * 由 telegram 模块实现；通知模块不依赖 telegram 模块。实现只排队、不等发完（发送在机器人自己的发送线程里，按优先级、每个聊天每秒 ≤ 1 条）。
 */
public interface TelegramSender {

  /** 发送优先级：三档，高的先发。HIGH 安全提醒、强平预警和对客户操作的回复；NORMAL 成交、资金；LOW 其他 */
  enum Priority {
    HIGH,
    NORMAL,
    LOW
  }

  /** 交出去的结果 */
  enum Result {
    /** 已排队，等发送线程发出 */
    QUEUED,
    /** 这个客户没有 Telegram 账户 */
    NOT_LINKED,
    /** 机器人没开通（没配令牌）或后台关了机器人 */
    BOT_OFF
  }

  /**
   * @param text 纯文本（不解析 Markdown / HTML）
   * @param viewPath 提醒里「查看」按钮要打开的网页客户端路径（例如 {@code /positions}）；为空不加按钮。按钮是 login_url 按钮，网页地址没配置时也不加
   * @param done 发完（或确定发不出）时回调：成功传 {@code null}，失败传原因（不含令牌）；只在返回 {@link Result#QUEUED} 时回调。
   *     发送队列在内存里：进程重启时还没发出的不会回调（通知记录停在"发送中"）
   */
  default Result send(long userId, String text, Priority priority, String viewPath, java.util.function.Consumer<String> done) {
    return send(userId, text, priority, viewPath, java.util.List.of(), done);
  }

  /**
   * 第 4 批 4b：发给还没绑账户的 Telegram 用户（找回申请的申请人用新 TG 申请，换绑执行前它不对应任何客户号；换绑后通知原来的 TG）。
   * 只排队；没配令牌、后台关了机器人时返回 {@link Result#BOT_OFF}。默认实现（测试替身）什么都不发
   */
  default Result sendToChat(long telegramId, String text, Priority priority) {
    return Result.BOT_OFF;
  }

  /** 第 4 批 4b：找回申请的按钮数据前缀（后面跟申请编号）：「不是我」/「不输，直接冻结提现」/「撤销」 */
  String ACTION_RECOVERY_OBJECT = "rcno:";
  String ACTION_RECOVERY_FREEZE = "rcfz:";
  String ACTION_RECOVERY_REVOKE = "rcrv:";

  /** 按钮数据：「不是我，退出所有网页会话」（机器人认这个，作废这个客户的全部网页会话） */
  String ACTION_LOGOUT_ALL = "logoutall";

  /** 按钮数据：自己冻结提现（机器人先让客户确认，来源 BOT_SELF）；12/01 新设备提醒里的「不是我，冻结提现」 */
  String ACTION_FREEZE = "wdfreeze";

  /** 提醒里额外的回调按钮（例如"刚在浏览器里登录"的「不是我，退出所有网页会话」）；data 是机器人认的按钮数据 */
  record Action(String text, String data) {}

  /** 同上，另外加几个回调按钮 */
  Result send(long userId, String text, Priority priority, String viewPath, java.util.List<Action> actions, java.util.function.Consumer<String> done);

  /**
   * 12/01（Amos "A+B"）怎么发：silent = 静默（Bot API sendMessage 的 disable_notification）；deviceNotice = 这是新设备提醒，
   * 发出后记下消息编号，下次机器人发主菜单时删掉（deleteMessage）
   */
  record Delivery(boolean silent, boolean deviceNotice) {
    public static final Delivery NORMAL = new Delivery(false, false);
    public static final Delivery DEVICE_NOTICE = new Delivery(true, true);
  }

  /** 同上，指定怎么发。默认实现（测试替身）忽略 delivery */
  default Result send(long userId, String text, Priority priority, String viewPath, java.util.List<Action> actions, Delivery delivery,
      java.util.function.Consumer<String> done) {
    return send(userId, text, priority, viewPath, actions, done);
  }
}
