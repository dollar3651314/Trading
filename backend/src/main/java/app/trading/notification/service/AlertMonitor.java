package app.trading.notification.service;

import app.trading.common.health.AlertCheck;
import app.trading.common.health.AlertProperties;
import app.trading.notification.api.MailApi;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 监控告警邮件（需求 v2 E8，AC2-20）：每 15 秒把各模块的 {@link AlertCheck}（行情全部断流、扫块停滞、链节点连不上、邮件连续发送失败）查一遍，
 * 某一项变成异常时给告警邮箱（{@code FX_ALERT_EMAILS}）发"告警"邮件，恢复时发"已恢复"邮件。
 * <ul>
 *   <li><b>节流</b>：同一项告警在 {@code trading.alert.throttle}（默认 30 分钟）内只发一封告警邮件。反复断开又恢复时，节流期内新开始的异常不发；
 *       如果异常一直持续到节流期满，再发一封。恢复邮件只在这次异常发过告警邮件时才发（没发告警就不发恢复，避免只收到"已恢复"）。</li>
 *   <li>邮件按邮箱发（{@link MailApi}，模板 {@code OPS_ALERT}、{@code OPS_RECOVERED}，中英文各一份；测试环境标题带"[测试]"），
 *       写成邮件任务，2 秒内由 {@link NotifyWorker} 发出，失败按任务表退避重试。收件人为空时只写日志。</li>
 *   <li>每次变化都写日志（异常 ERROR、恢复 WARN），没有邮箱也能在日志里查到。</li>
 *   <li>健康检查里的 {@code alerts} 不经过这里（直接调用各项检查），这里只管发邮件；{@code trading.alert.enabled=false}（后端测试）时不定时运行。</li>
 * </ul>
 * <b>一轮合并成一封（11/30 PR #73 审查）</b>：报价服务的告警按品种单独一项后，切换报价源时可能同一分钟二三十项一起变异常、确认后又一起恢复。
 * 一轮检查里只有一个变化、并且没有别的项还在异常时，照旧发这一项的告警 / 恢复邮件；否则这一轮只发一封汇总邮件（模板 OPS_ALERT_DIGEST，V49），
 * 标题写清楚是什么、多少个（例如"告警：报价一直异常、等确认 8 个（新增 8）"），正文列出新增异常（包括节流期满再提醒的）、已恢复、仍然异常的项（最多列 {@value #TAIL_MAX} 个）。
 * 每一项的节流、"发过告警才发恢复"不变。
 * 状态只在内存里：应用重启后，还在异常的项会重新发一封告警邮件。某一项不再出现（不再检查，例如热钱包余额告警的下限改回 0）时只清掉状态，不发恢复邮件。
 */
@Component
class AlertMonitor {

  private static final Logger log = LoggerFactory.getLogger(AlertMonitor.class);
  static final String ALERT_TEMPLATE = "OPS_ALERT";
  static final String RECOVERED_TEMPLATE = "OPS_RECOVERED";
  /** 一轮多个变化时的汇总邮件（V49） */
  static final String DIGEST_TEMPLATE = "OPS_ALERT_DIGEST";
  /** 汇总邮件里"仍然异常"最多列几个 */
  static final int TAIL_MAX = 20;

  /** 一项告警的状态 */
  private static final class State {
    boolean down;
    Instant since;
    /** 这一项最近一次发告警邮件的时间（跨多次异常保留，用来节流） */
    Instant lastMailAt;
    /** 这次异常发过告警邮件 */
    boolean mailed;
    /** 最近一次的告警项（汇总邮件里列"仍然异常"用） */
    AlertCheck.Item last;
  }

  /** 这一轮要发的变化：新异常（或节流期满再提醒）、恢复 */
  private record Event(AlertCheck.Item item, Instant since, boolean down) {}

  private final List<AlertCheck> checks;
  private final AlertProperties props;
  private final MailApi mail;
  private final Clock clock;
  private final Map<String, State> states = new HashMap<>();

  AlertMonitor(List<AlertCheck> checks, AlertProperties props, MailApi mail, Clock clock) {
    this.checks = checks;
    this.props = props;
    this.mail = mail;
    this.clock = clock;
  }

  @Scheduled(fixedDelay = 15_000, initialDelay = 30_000)
  void tick() {
    if (!props.enabled()) return;
    try {
      check();
    } catch (RuntimeException e) {
      log.error("监控告警检查失败", e);
    }
  }

  /** 查一遍，按变化发邮件。测试里直接调用 */
  synchronized void check() {
    Instant now = clock.instant();
    Set<String> seen = new HashSet<>();
    List<Event> events = new java.util.ArrayList<>();
    boolean allEvaluated = true;
    for (AlertCheck c : checks) {
      List<AlertCheck.Item> items;
      try {
        items = c.evaluate();
      } catch (RuntimeException e) {
        log.error("告警检查出错 {}", c.getClass().getSimpleName(), e);
        allEvaluated = false;
        continue;
      }
      for (AlertCheck.Item i : items) {
        seen.add(i.name());
        update(i, now, events);
      }
    }
    // 不再检查的项（例如热钱包余额告警的下限改回 0）：不发恢复邮件，只清掉状态，以后重新启用时按新的一次异常处理。
    // 有检查出错时这一轮不清（出错的检查的项本轮没有出现，不代表不再检查）
    if (allEvaluated) {
      for (Map.Entry<String, State> e : states.entrySet()) {
        State s = e.getValue();
        if (s.down && !seen.contains(e.getKey())) {
          log.warn("监控告警项不再检查（配置改了），清除异常状态：{}，异常开始于 {}", e.getKey(), time(s.since));
          s.down = false;
          s.mailed = false;
        }
      }
    }
    deliver(events, now);
  }

  /** 发这一轮的邮件：只有一个变化并且没有别的项还在异常时照旧一项一封，否则合并成一封 */
  private void deliver(List<Event> events, Instant now) {
    if (events.isEmpty()) return;
    Set<String> evNames = new HashSet<>();
    events.forEach(e -> evNames.add(e.item().name()));
    List<Map.Entry<String, State>> still = states.entrySet().stream().filter(e -> e.getValue().down && !evNames.contains(e.getKey()))
        .sorted(Map.Entry.comparingByKey()).toList();
    if (events.size() == 1 && still.isEmpty()) {
      Event e = events.getFirst();
      AlertCheck.Item i = e.item();
      if (e.down()) send(ALERT_TEMPLATE, Map.of("itemZh", i.titleZh(), "itemEn", i.titleEn(), "detail", i.detail(), "since", time(e.since())));
      else send(RECOVERED_TEMPLATE, Map.of("itemZh", i.titleZh(), "itemEn", i.titleEn(), "since", time(e.since()), "at", time(now)));
      return;
    }
    List<Event> down = events.stream().filter(Event::down).toList();
    List<Event> up = events.stream().filter(e -> !e.down()).toList();
    // 标题：按种类（标题里"："前面的部分）数
    Map<String, int[]> zh = new java.util.LinkedHashMap<>();
    Map<String, int[]> en = new java.util.LinkedHashMap<>();
    for (Event e : events) {
      int k = e.down() ? 0 : 1;
      zh.computeIfAbsent(kind(e.item().titleZh(), "："), x -> new int[3])[k]++;
      en.computeIfAbsent(kind(e.item().titleEn(), ": "), x -> new int[3])[k]++;
    }
    for (Map.Entry<String, State> e : still) {
      AlertCheck.Item i = e.getValue().last;
      int[] a = zh.get(kind(i.titleZh(), "："));
      if (a != null) a[2]++;
      int[] b = en.get(kind(i.titleEn(), ": "));
      if (b != null) b[2]++;
    }
    String subjectZh = String.join("；", zh.entrySet().stream().map(x -> {
      int[] c = x.getValue();
      String s = c[0] > 0 ? x.getKey() + " " + (c[0] + c[2]) + " 个（新增 " + c[0] + "）" : x.getKey() + " 恢复 " + c[1] + " 个";
      if (c[0] > 0 && c[1] > 0) s += "，恢复 " + c[1] + " 个";
      if (c[0] == 0 && c[2] > 0) s += "（还有 " + c[2] + " 个没恢复）";
      return s;
    }).toList());
    String subjectEn = String.join("; ", en.entrySet().stream().map(x -> {
      int[] c = x.getValue();
      String s = c[0] > 0 ? x.getKey() + ": " + (c[0] + c[2]) + " (" + c[0] + " new)" : x.getKey() + ": " + c[1] + " recovered";
      if (c[0] > 0 && c[1] > 0) s += ", " + c[1] + " recovered";
      if (c[0] == 0 && c[2] > 0) s += " (" + c[2] + " still down)";
      return s;
    }).toList());
    long other = still.stream().filter(e -> !zh.containsKey(kind(e.getValue().last.titleZh(), "："))).count();
    if (other > 0) {
      subjectZh += "；另有 " + other + " 项仍然异常";
      subjectEn += "; " + other + " other(s) still down";
    }
    StringBuilder d = new StringBuilder();
    StringBuilder de = new StringBuilder();
    if (!down.isEmpty()) {
      d.append("\n新增异常（").append(down.size()).append("）：");
      for (Event e : down) d.append("\n- ").append(e.item().titleZh()).append("：").append(e.item().detail()).append("（开始于 ").append(time(e.since())).append("）");
      de.append("\nNew (").append(down.size()).append("):");
      for (Event e : down) de.append("\n- ").append(e.item().titleEn()).append(" (since ").append(time(e.since())).append(")");
    }
    if (!up.isEmpty()) {
      d.append("\n已恢复（").append(up.size()).append("）：");
      for (Event e : up) d.append("\n- ").append(e.item().titleZh()).append("（异常开始于 ").append(time(e.since())).append("）");
      de.append("\nRecovered (").append(up.size()).append("):");
      for (Event e : up) de.append("\n- ").append(e.item().titleEn());
    }
    if (!still.isEmpty()) {
      d.append("\n仍然异常（").append(still.size()).append("）：");
      still.stream().limit(TAIL_MAX).forEach(e -> d.append("\n- ").append(e.getValue().last.titleZh()).append("（开始于 ").append(time(e.getValue().since)).append("）"));
      if (still.size() > TAIL_MAX) d.append("\n- ……另外 ").append(still.size() - TAIL_MAX).append(" 项，见健康检查 /api/health 的 alerts");
      de.append("\nStill down (").append(still.size()).append(")");
    }
    String prefixZh = down.isEmpty() ? (still.isEmpty() ? "已恢复：" : "部分恢复：") : "告警：";
    String prefixEn = down.isEmpty() ? (still.isEmpty() ? "Recovered: " : "Partly recovered: ") : "Alert: ";
    log.warn("监控告警汇总邮件：{}{}", prefixZh, subjectZh);
    send(DIGEST_TEMPLATE, Map.of("titleZh", prefixZh + subjectZh, "titleEn", prefixEn + subjectEn, "bodyZh", d.toString().strip(), "bodyEn", de.toString().strip(),
        "at", time(now)));
  }

  /** 告警项标题里分隔符前面的部分（"报价一直异常、等确认：USDJPY" → "报价一直异常、等确认"）；没有分隔符就是整个标题 */
  private static String kind(String title, String sep) {
    int k = title.indexOf(sep);
    return k > 0 ? title.substring(0, k) : title;
  }

  private void update(AlertCheck.Item i, Instant now, List<Event> events) {
    State s = states.computeIfAbsent(i.name(), k -> new State());
    s.last = i;
    if (!i.ok()) {
      if (!s.down) {
        s.down = true;
        s.since = now;
        s.mailed = false;
        log.error("监控告警：{}（{}）：{}", i.titleZh(), i.name(), i.detail());
      }
      boolean throttled = s.lastMailAt != null && Duration.between(s.lastMailAt, now).compareTo(props.throttle()) < 0;
      if (!s.mailed && !throttled) {
        events.add(new Event(i, s.since, true));
        s.mailed = true;
        s.lastMailAt = now;
      }
    } else if (s.down) {
      log.warn("监控告警已恢复：{}（{}），异常开始于 {}", i.titleZh(), i.name(), time(s.since));
      if (s.mailed) events.add(new Event(i, s.since, false));
      s.down = false;
      s.mailed = false;
    }
  }

  private void send(String template, Map<String, String> params) {
    List<String> to = props.recipients();
    if (to.isEmpty()) {
      log.warn("没有配置告警邮箱（FX_ALERT_EMAILS），只记了日志：{} {}", template, params);
      return;
    }
    for (String email : to) {
      try {
        mail.send(email, template, params);
      } catch (RuntimeException e) {
        log.error("告警邮件写入发送任务失败 {}", template, e);
      }
    }
  }

  private static String time(Instant t) {
    return t.truncatedTo(ChronoUnit.SECONDS).toString();
  }
}
