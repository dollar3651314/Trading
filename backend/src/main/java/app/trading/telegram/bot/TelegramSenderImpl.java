package app.trading.telegram.bot;

import app.trading.account.api.TelegramAccountApi;
import app.trading.common.config.ConfigKey;
import app.trading.common.config.SystemConfig;
import app.trading.notification.api.TelegramSender;
import app.trading.notification.api.TelegramSender.Delivery;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.objects.LoginUrl;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;

/**
 * 通知模块交来的提醒：找到客户的 TG 账户（私聊的聊天编号就是 TG 用户编号），按优先级排进发送队列。
 * 提醒里的「查看」直达对应页面（一键登录模式是 login_url 按钮，退路模式是回调按钮，网页地址没配置时不加）；可以另外加回调按钮（{@link Action}）。没配令牌、后台关了机器人时返回 {@link Result#BOT_OFF}。
 */
public class TelegramSenderImpl implements TelegramSender {

  /** Telegram 一条消息最多 4096 个字符 */
  static final int MAX_TEXT = 4096;

  private final TelegramProperties props;
  private final TelegramAccountApi accounts;
  private final SystemConfig config;
  private final TelegramOutbox outbox;

  public TelegramSenderImpl(TelegramProperties props, TelegramAccountApi accounts, SystemConfig config, TelegramOutbox outbox) {
    this.props = props;
    this.accounts = accounts;
    this.config = config;
    this.outbox = outbox;
  }

  @Override
  public Result send(long userId, String text, Priority priority, String viewPath, List<Action> actions, Consumer<String> done) {
    return send(userId, text, priority, viewPath, actions, Delivery.NORMAL, done);
  }

  @Override
  public Result send(long userId, String text, Priority priority, String viewPath, List<Action> actions, Delivery delivery, Consumer<String> done) {
    if (outbox == null || !props.configured() || "false".equalsIgnoreCase(config.text(ConfigKey.TELEGRAM_ENABLED, "true").strip())) return Result.BOT_OFF;
    var acc = accounts.byUserId(userId);
    if (acc.isEmpty()) return Result.NOT_LINKED;
    long chat = acc.get().telegramId();
    String t = text.length() > MAX_TEXT ? text.substring(0, MAX_TEXT - 1) + "…" : text;
    SendMessage.SendMessageBuilder<?, ?> m = SendMessage.builder().chatId(chat).text(t);
    List<InlineKeyboardRow> rows = new ArrayList<>();
    if (viewPath != null && props.hasWebUrl()) rows.add(new InlineKeyboardRow(open(props, "查看", viewPath)));
    for (Action a : actions == null ? List.<Action>of() : actions) {
      rows.add(new InlineKeyboardRow(InlineKeyboardButton.builder().text(a.text()).callbackData(a.data()).build()));
    }
    if (!rows.isEmpty()) {
      InlineKeyboardMarkup kb = InlineKeyboardMarkup.builder().keyboard(rows).build();
      m.replyMarkup(kb);
      // 12/01 加固 D：带网页链接（「查看」）的提醒不能转发、不能保存（见 UpdateHandler.send）
      if (UpdateHandler.carriesWebLink(kb)) m.protectContent(true);
    }
    // 12/01 A：新设备提醒静默发送（Bot API sendMessage 的 disable_notification："Sends the message silently. Users will receive a notification with no sound."）
    if (delivery != null && delivery.silent()) m.disableNotification(true);
    // 12/01 B：新设备提醒发出后记下消息编号，下次发主菜单时删掉；上一条还没删的（连着两次新设备）现在就删
    java.util.function.Consumer<java.io.Serializable> result = delivery != null && delivery.deviceNotice() ? res -> {
      if (res instanceof org.telegram.telegrambots.meta.api.objects.message.Message msg && msg.getMessageId() != null) {
        accounts.rememberDeviceNotice(userId, msg.getMessageId()).ifPresent(old -> deleteQuietly(outbox, chat, old));
      }
    } : null;
    outbox.offer(chat, priority, m.build(), done, result);
    return Result.QUEUED;
  }

  @Override
  public Result sendToChat(long telegramId, String text, Priority priority) {
    if (outbox == null || !props.configured() || "false".equalsIgnoreCase(config.text(ConfigKey.TELEGRAM_ENABLED, "true").strip())) return Result.BOT_OFF;
    String t = text.length() > MAX_TEXT ? text.substring(0, MAX_TEXT - 1) + "…" : text;
    outbox.offer(telegramId, priority, SendMessage.builder().chatId(telegramId).text(t).build(), null);
    return Result.QUEUED;
  }

  /**
   * 打开网页的按钮（第 2 批；11/28 Amos 定最终做法）：
   * <ul>
   *   <li>一次性链接模式（默认）：<b>普通网址按钮，不带令牌</b>（{@code 网页地址/path?from=tg}），按客户"在应用内打开链接"的设置在 Telegram 里打开；
   *       7 天内用过网页（机器人会话 7 天滑动有效期）就直接进入。没有有效会话时网页显示「回到机器人继续」，深链接 /start open 让机器人发一整套新菜单，
   *       其中「打开交易」是 60 秒一次性链接（{@link UpdateHandler}）。</li>
   *   <li>一键登录模式：login_url 按钮（落地页验过身份后直达 path）。</li>
   * </ul>
   * 网页地址没配置时调用方不加这个按钮
   */
  static InlineKeyboardButton open(TelegramProperties props, String text, String path) {
    if (props.linkMode()) return InlineKeyboardButton.builder().text(text).url(plainUrl(props, path)).build();
    return InlineKeyboardButton.builder().text(text).loginUrl(new LoginUrl(props.loginUrl(path))).build();
  }

  /**
   * 删一条机器人自己发的消息，失败不管（Bot API deleteMessage：只能删 48 小时内的；已经删了、客户删了的也会失败）。
   * 低优先级排队，不挤掉别的消息
   */
  static void deleteQuietly(TelegramOutbox outbox, long chat, long messageId) {
    if (outbox == null || messageId > Integer.MAX_VALUE) return;
    outbox.offer(chat, Priority.LOW, org.telegram.telegrambots.meta.api.methods.updatingmessages.DeleteMessage.builder().chatId(chat).messageId((int) messageId).build(),
        err -> {
          if (err != null) LoggerHolder.log.debug("删旧的新设备提醒没有成功（可能超过 48 小时或已删除）：{}", err);
        });
  }

  private static final class LoggerHolder {
    static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(TelegramSenderImpl.class);
  }

  /** 普通网址：网页地址 + path，再加 from=tg（网页据此在没有会话时显示「回到机器人继续」） */
  static String plainUrl(TelegramProperties props, String path) {
    String p = path == null || path.isBlank() || !path.startsWith("/") ? "/" : path;
    return props.base() + p + (p.contains("?") ? "&" : "?") + "from=tg";
  }
}
