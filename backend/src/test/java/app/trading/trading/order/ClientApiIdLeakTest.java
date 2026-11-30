package app.trading.trading.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import app.trading.account.api.AccountApi;
import app.trading.notification.api.NotifyApi;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 契约测试（11/30 Amos 选方案 A，C128）：客户能拿到的接口响应、WebSocket 推送里不能出现内部自增编号。
 * 造一个什么都有的客户（持仓、挂单、资金流水、白名单、站内信、找回申请、充值、提现、KYC），把客户端会调的读接口全调一遍、
 * 造数据时调的写接口（下单、追加保证金、部分平仓、加白名单、提交和撤销提现）的响应也一起扫，
 * 递归扫每个字段：名字是 id / xxxId / xxxNo 的值不能等于这个客户在库里的任何内部 id（客户、交易账户、订单、持仓、流水、白名单、站内信、找回申请），
 * 也不能有 userId、accountId 这类字段。推送：监听 TradingPush.send 收到的每一条，同样扫。
 */
class ClientApiIdLeakTest extends TradingTestSupport {

  static final String ETH_ADDR = "0x5aAeb6053F3E94C9b9A09f33669435E7Ef1BeAed";
  static final List<String> GETS = List.of("/api/me/session", "/api/me/profile", "/api/trading/account", "/api/trading/positions", "/api/trading/orders",
      "/api/trading/history", "/api/trading/ledger?range=all", "/api/wallet/deposits", "/api/wallet/whitelist", "/api/wallet/withdrawals",
      "/api/wallet/withdraw-info", "/api/notifications", "/api/notifications/unread-count", "/api/me/recoveries", "/api/me/kyc", "/api/me/withdraw-pin",
      "/api/me/withdraw-freeze", "/api/me/notify-prefs");

  @Autowired AccountApi accounts;
  @Autowired NotifyApi notify;
  @MockitoSpyBean TradingPush push;
  final ObjectMapper json = new ObjectMapper();

  /** 写接口的响应也要扫（#62 审查）：先记下来，等全部内部 id 都有了再一起扫 */
  final List<String[]> writes = new ArrayList<>();

  JsonNode send(Cookie c, String path, String body) throws Exception {
    var r = mvc.perform(post(path).cookie(c).contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse();
    assertThat(r.getStatus()).as(path + " " + r.getContentAsString()).isEqualTo(200);
    writes.add(new String[] {"POST " + path, r.getContentAsString()});
    return r.getContentAsString().isEmpty() ? null : json.readTree(r.getContentAsString());
  }

  /** 这个客户在库里的全部内部 id（字符串） */
  Set<String> internalIds(long uid) {
    Set<String> ids = new HashSet<>();
    ids.add(String.valueOf(uid));
    for (String sql : List.of("SELECT id FROM trading_account WHERE user_id = ?", "SELECT id FROM trading_order WHERE user_id = ?",
        "SELECT id FROM trading_position WHERE user_id = ?", "SELECT l.id FROM trading_ledger l JOIN trading_account a ON a.id = l.account_id WHERE a.user_id = ?",
        "SELECT id FROM wallet_whitelist WHERE user_id = ?", "SELECT id FROM notify_message WHERE user_id = ?", "SELECT id FROM account_recovery WHERE user_id = ?",
        "SELECT id FROM wallet_deposit WHERE user_id = ?", "SELECT id FROM wallet_withdrawal WHERE user_id = ?", "SELECT id FROM account_kyc_application WHERE user_id = ?")) {
      for (Long id : jdbc.queryForList(sql, Long.class, uid)) ids.add(String.valueOf(id));
    }
    return ids;
  }

  static boolean idLike(String field) {
    return field.equals("id") || field.endsWith("Id") || field.endsWith("No") || field.equals("ref");
  }

  /** 递归找泄露：返回 "路径=值" */
  static void scan(String path, JsonNode n, Set<String> internal, List<String> leaks) {
    if (n == null) return;
    if (n.isObject()) {
      for (var e : n.properties()) {
        String k = e.getKey();
        JsonNode v = e.getValue();
        if (k.equals("userId") || k.equals("accountId")) leaks.add(path + "." + k + "（不该有这个字段）");
        if (idLike(k) && v.isValueNode() && !v.isNull() && internal.contains(v.asString())) leaks.add(path + "." + k + "=" + v.asString());
        scan(path + "." + k, v, internal, leaks);
      }
    } else if (n.isArray()) {
      int i = 0;
      for (JsonNode x : n) scan(path + "[" + i++ + "]", x, internal, leaks);
    }
  }

  @Test
  void 客户接口和推送里没有内部编号() throws Exception {
    baseQuotes();
    Cookie c = login();
    JsonNode session = json.readTree(mvc.perform(get("/api/me/session").cookie(c)).andReturn().getResponse().getContentAsString());
    long uid = accounts.userIdByCustomerCode(session.get("customerCode").asString()).orElseThrow();

    // 什么都造一点：市价单（持仓）、限价单（挂单）、白名单、站内信、找回申请；资金流水在 login() 里已经有入金
    send(c, "/api/trading/orders", "{\"symbol\":\"XAUUSD\",\"type\":\"market\",\"side\":\"buy\",\"lots\":\"0.02\",\"leverage\":100,\"clientOrderId\":\"leak-1\"}");
    send(c, "/api/trading/orders", "{\"symbol\":\"XAUUSD\",\"type\":\"limit\",\"side\":\"buy\",\"lots\":\"0.01\",\"leverage\":100,\"limitPrice\":\"4000\",\"clientOrderId\":\"leak-2\"}");
    JsonNode wl = send(c, "/api/wallet/whitelist", "{\"network\":\"ERC20\",\"address\":\"" + ETH_ADDR + "\",\"label\":\"冷钱包\"}");
    // 持仓：追加保证金、平掉一部分（写接口的响应）
    String pos = json.readTree(mvc.perform(get("/api/trading/positions").cookie(c)).andReturn().getResponse().getContentAsString()).get(0).get("id").asString();
    send(c, "/api/trading/positions/" + pos + "/margin", "{\"amount\":\"1\"}");
    send(c, "/api/trading/positions/" + pos + "/close", "{\"lots\":\"0.01\"}");
    // 充值一笔（直接造）、提现一笔（KYC 通过、白名单生效后走接口），再撤销
    jdbc.update("INSERT INTO wallet_deposit (public_no, chain, tx_hash, log_index, block_number, block_hash, from_address, to_address, user_id, amount, status, confirmations) "
        + "VALUES (?, 'ERC20', ?, 0, 1, '0x1', '0xa', '0xb', ?, 50, 'CREDITED', 12)", app.trading.common.id.Snowflake.shared(1).next(),
        "0x" + String.format("%064x", System.nanoTime()), uid);
    jdbc.update("INSERT INTO account_kyc_application (user_id, doc_type, doc_number, front_key, back_key, selfie_key, status) VALUES (?, 'PASSPORT', ?, 'f', 'b', 's', 'APPROVED')",
        uid, "P" + uid);
    jdbc.update("UPDATE wallet_whitelist SET active_at = created_at - INTERVAL 1 HOUR WHERE user_id = ?", uid);
    JsonNode wd = send(c, "/api/wallet/withdrawals", "{\"whitelistId\":\"" + wl.get("id").asString() + "\",\"amount\":\"20\"}");
    send(c, "/api/wallet/withdrawals/" + wd.get("id").asString() + "/cancel", "");
    notify.toUser(uid, "KYC_APPROVED", Map.of());
    jdbc.update("INSERT INTO account_recovery (public_code, kind, user_id, status, created_at) VALUES (?, 'PIN_RESET', ?, 'PROOF', NOW(3))",
        app.trading.common.id.PublicCodes.recovery(), uid);

    Set<String> internal = internalIds(uid);
    for (String t : List.of("trading_position", "trading_order", "wallet_whitelist", "notify_message", "account_recovery", "wallet_deposit", "wallet_withdrawal",
        "account_kyc_application")) {
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + t + " WHERE user_id = ?", Integer.class, uid)).as("造出来了：" + t).isPositive();
    }
    List<String> leaks = new ArrayList<>();
    for (String path : GETS) {
      var r = mvc.perform(get(path).cookie(c)).andReturn().getResponse();
      assertThat(r.getStatus()).as(path + " " + r.getContentAsString()).isEqualTo(200);
      scan(path, json.readTree(r.getContentAsString()), internal, leaks);
    }
    for (String[] w : writes) if (!w[1].isEmpty()) scan(w[0], json.readTree(w[1]), internal, leaks);
    assertThat(writes).as("写接口都调到了").hasSizeGreaterThanOrEqualTo(7);
    // 推送（站内信、交易事件……）
    ArgumentCaptor<Object> sent = ArgumentCaptor.forClass(Object.class);
    verify(push, atLeastOnce()).send(org.mockito.ArgumentMatchers.eq(uid), sent.capture());
    for (Object m : sent.getAllValues()) scan("ws", json.valueToTree(m), internal, leaks);

    assertThat(leaks).as("客户接口 / 推送里露出了内部编号").isEmpty();
    // 公开编号的样子
    String body = mvc.perform(get("/api/trading/ledger?range=all").cookie(c)).andReturn().getResponse().getContentAsString();
    assertThat(json.readTree(body).get("items").get(0).get("id").asString()).matches("L-[23456789ABCDEFGHJKMNPQRSTUVWXYZ]{12}");
    assertThat(json.readTree(mvc.perform(get("/api/wallet/whitelist").cookie(c)).andReturn().getResponse().getContentAsString()).get(0).get("id").asString())
        .startsWith("W-");
    assertThat(json.readTree(mvc.perform(get("/api/me/recoveries").cookie(c)).andReturn().getResponse().getContentAsString()).get(0).get("id").asString())
        .startsWith("R-");
  }
}
