package app.trading.trading.order;

import app.trading.common.config.ConfigKey;
import app.trading.common.config.SystemConfig;
import app.trading.common.error.BizException;
import app.trading.common.error.ValidationException;
import app.trading.common.id.Snowflake;
import app.trading.market.api.MarketApi;
import app.trading.market.api.MarketQuote;
import app.trading.market.api.SymbolSpec;
import app.trading.risk.api.RiskApi;
import app.trading.trading.api.AccountSnapshot;
import app.trading.trading.api.Bucket;
import app.trading.trading.api.LedgerApi;
import app.trading.trading.api.LedgerCommand;
import app.trading.trading.api.LedgerEntryType;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.List;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 下单、撤单（S7）和改单（S8）。下单顺序：
 * <ol>
 *   <li>同一个 clientOrderId 已经下过单 → 直接返回第一次的结果（幂等）</li>
 *   <li>字段格式，全部错误一次返回（C56）</li>
 *   <li>能不能开仓：交易时段、品种暂停、全局暂停、报价可成交、汇率有效、杠杆上限（需求 4.3-9）</li>
 *   <li>止盈止损方向（以成交参考价或限价为基准）</li>
 *   <li>事务里锁账户行 → 持仓上限 → 可用余额 → 写订单、持仓、账本</li>
 * </ol>
 * 可用余额的口径见 {@link Funds}。
 */
@Service
@EnableConfigurationProperties(TradingProperties.class)
class OrderService {

  static final String BIZ_ORDER = "ORDER";
  static final String BIZ_ORDER_MODIFY = "ORDER_MODIFY";

  private final OrderMapper mapper;
  private final LedgerApi ledger;
  private final MarketApi market;
  private final RiskApi risk;
  private final TradingProperties props;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final Funds funds;
  private final PositionService positionService;
  private final TradingEvents events;
  private final SystemConfig config;
  private final Snowflake ids;
  private final MeterRegistry metrics;
  private final Shortfalls shortfalls;

  OrderService(OrderMapper mapper, LedgerApi ledger, MarketApi market, RiskApi risk, TradingProperties props, TransactionTemplate tx, Clock clock, Funds funds,
      PositionService positions, TradingEvents events, SystemConfig config, Snowflake ids, MeterRegistry metrics, Shortfalls shortfalls) {
    this.shortfalls = shortfalls;
    this.mapper = mapper;
    this.ledger = ledger;
    this.market = market;
    this.risk = risk;
    this.props = props;
    this.tx = tx;
    this.clock = clock;
    this.funds = funds;
    this.positionService = positions;
    this.events = events;
    this.config = config;
    this.ids = ids;
    this.metrics = metrics;
  }

  /** 校验通过后的请求；amount = 按金额（12/01），这时 leverage 为空、margin 是客户填的本金 */
  private record Checked(SymbolSpec spec, boolean limit, Side side, BigDecimal lots, BigDecimal leverage, BigDecimal limitPrice, BigDecimal tp, BigDecimal sl,
      boolean amount, BigDecimal margin) {}

  /** 倍数字段 DECIMAL(12,2) 能存的最大值（技术上限，不是风控上限：按金额不设杠杆上限，Amos 12/01） */
  static final BigDecimal LEVERAGE_STORAGE_MAX = new BigDecimal("9999999999.99");

  PlaceOrder.Result place(long userId, PlaceOrder req) {
    return place(userId, req, null);
  }

  /** clientIp：下单时的客户端 IP（V54，记在订单上，后台风控配对用；客户接口不返回） */
  PlaceOrder.Result place(long userId, PlaceOrder req, String clientIp) {
    if (req.clientOrderId() != null) {
      OrderRow existing = mapper.findByClientId(userId, req.clientOrderId());
      if (existing != null) return resultOf(existing);
    }
    Checked c = validate(req);
    SymbolSpec spec = c.spec();

    if (!market.isTradingOpen(spec.code(), clock.instant())) throw reject("TRADING_CLOSED", "不在交易时段");
    // 报价源没有"交易用途"授权的品种只显示、不开仓（第 2 批，TQ-11 A；生产才检查，测试环境不受限制）
    if (!market.quoteTradingAllowed(spec.code())) throw reject("SYMBOL_NOT_TRADABLE", "该品种暂不开放交易");
    // 品种配置的暂停、风控的暂停（手动、净敞口自动禁开）、两家报价源偏差过大的暂停（负责人 2026-10-17 选 B），
    // 对客户都是同一个原因"品种暂停开仓"，不暴露风控和报价源信息（T5）
    if (spec.openPaused() || risk.symbolOpenPaused(spec.code()) || market.quoteDeviationPaused(spec.code())) throw reject("SYMBOL_PAUSED", "品种暂停开仓");
    if (risk.globalOpenPaused()) throw reject("GLOBAL_PAUSED", "全局暂停开仓");
    // 12/01 按金额（V54）：自动暂停打开（默认关）、这个品种当日穿仓合计达到阈值时，只拒按金额开仓，客户看到的同样是"品种暂停开仓"
    if (c.amount() && shortfalls.amountPaused(spec.code())) throw reject("SYMBOL_PAUSED", "品种暂停开仓");
    MarketQuote q = market.quote(spec.code()).filter(MarketQuote::executable)
        .orElseThrow(() -> reject("QUOTE_UNAVAILABLE", "报价暂不可用"));
    BigDecimal rate = market.liveUsdRate(spec.quoteCcy()).orElseThrow(() -> reject("RATE_STALE", "汇率失效"));
    // 12/01 按金额：不设杠杆上限（Amos），客户端传来的 leverage 一律不看，倍数由服务端按成交价算
    if (!c.amount() && c.leverage().compareTo(BigDecimal.valueOf(spec.maxLeverage())) > 0) throw reject("LEVERAGE_EXCEEDED", "超过杠杆上限");

    BigDecimal price = c.limit() ? c.limitPrice() : c.side().openPrice(q);
    ValidationException.Collector dir = new ValidationException.Collector();
    Checks.tpSl(dir, c.side(), c.tp(), c.sl(), price);
    dir.throwIfAny();

    BigDecimal notional = OrderCalc.notionalUsd(price, c.lots(), spec.contractSize(), rate);
    BigDecimal leverage;
    BigDecimal margin;
    if (c.amount()) {
      // 按金额（12/01）：保证金就是客户填的本金；订单价值不能小于本金（倍数 ≥ 1）
      margin = c.margin();
      if (notional.compareTo(margin) < 0) throw reject("AMOUNT_BELOW_MARGIN", "下单金额不能小于本金");
      leverage = OrderCalc.leverageOf(notional, margin);
      if (leverage.compareTo(LEVERAGE_STORAGE_MAX) > 0) throw reject("POSITION_LIMIT", "超过持仓上限");
    } else {
      leverage = c.leverage();
      margin = OrderCalc.margin(notional, leverage);
    }
    BigDecimal fee = OrderCalc.fee(notional, spec.feeRate());

    PlaceOrder.Result result = tx.execute(st -> {
      AccountSnapshot acc = ledger.lock(userId);
      // 加锁后再查一次：同一个 clientOrderId 并发提交时，第二个在这里拿到第一个的结果
      OrderRow again = mapper.findByClientId(userId, req.clientOrderId());
      if (again != null) return resultOf(again);

      List<PositionRow> positions = mapper.openPositions(userId);
      List<OrderRow> pending = mapper.pendingOrders(userId);
      BigDecimal total = notional;
      for (PositionRow p : positions) total = total.add(p.notionalUsd);
      for (OrderRow o : pending) total = total.add(o.notionalUsd);
      if (total.compareTo(positionLimit()) > 0) throw reject("POSITION_LIMIT", "超过持仓上限");
      checkFxLimits(spec, notional, positions, pending, null);

      BigDecimal need = margin.add(fee);
      if (need.compareTo(funds.available(acc, positions)) > 0) throw reject("INSUFFICIENT_BALANCE", "可用余额不足");

      OrderRow o = new OrderRow();
      o.publicNo = ids.next();
      o.userId = userId;
      o.clientOrderId = req.clientOrderId();
      o.clientIp = clientIp == null || clientIp.length() > 45 ? null : clientIp;
      o.symbol = spec.code();
      o.orderType = c.limit() ? "LIMIT" : "MARKET";
      o.side = c.side().name();
      o.lots = c.lots();
      o.leverage = leverage;
      o.orderMode = c.amount() ? MarketApi.AMOUNT : MarketApi.LOTS;
      o.marginAmount = c.amount() ? margin : null;
      o.limitPrice = c.limitPrice();
      o.takeProfit = c.tp();
      o.stopLoss = c.sl();
      o.notionalUsd = notional;
      if (c.limit()) {
        // 挂单冻结保证金和手续费，成交时（S9）不会因为余额变化付不起手续费
        o.frozenAmount = need;
        o.status = "PENDING";
        mapper.insertOrder(o);
        post(userId, Bucket.ORDER_FROZEN, need, LedgerEntryType.ORDER_FREEZE, o.id, "限价单冻结 " + spec.code());
        return new PlaceOrder.Result("pending", String.valueOf(o.publicNo), null);
      }
      o.frozenAmount = BigDecimal.ZERO;
      o.status = "FILLED";
      mapper.insertOrder(o);
      PositionRow opened = positionService.openLocked(o, spec, price, rate);
      positionService.notifyMarketOpened(opened, spec);
      return new PlaceOrder.Result("filled", String.valueOf(o.publicNo), price.setScale(spec.digits()).toPlainString());
    });
    // 指标（E10）：成功下单的笔数，按市价成交 / 限价挂单分开
    metrics.counter("fx.orders.placed", "kind", result.kind()).increment();
    if ("filled".equals(result.kind())) {
      events.changed(userId, "positions", "account");
      events.trade(userId, "fill", spec.code(), null, result.price());
    } else {
      events.changed(userId, "orders", "account");
    }
    return result;
  }

  /** 改单请求：限价、手数、止盈止损（空表示不设）。杠杆和方向不能改。 */
  record ModifyOrder(String limitPrice, String lots, String takeProfit, String stopLoss) {}

  /**
   * 修改挂单：按新的限价和手数重算冻结金额，多退少补（AC-11）。持仓上限和可用余额的检查同下单。
   * 每次修改订单的 revision 加 1，冻结差额的账本幂等键用"订单号:revision"。
   */
  void modify(long userId, long orderId, ModifyOrder req) {
    tx.executeWithoutResult(st -> {
      AccountSnapshot acc = ledger.lock(userId);
      OrderRow o = mapper.lockPending(userId, orderId);
      if (o == null) throw new BizException("NOT_FOUND", "挂单不存在或已成交、已撤销");
      SymbolSpec spec = market.symbol(o.symbol).orElseThrow(() -> new BizException("NOT_FOUND", "品种不存在"));
      Side side = Side.valueOf(o.side);

      ValidationException.Collector errs = new ValidationException.Collector();
      BigDecimal price = Checks.decimal(errs, "limitPrice", req.limitPrice(), true);
      Checks.digits(errs, spec, "limitPrice", price);
      BigDecimal lots = Checks.decimal(errs, "lots", req.lots(), true);
      Checks.lots(errs, spec, lots);
      BigDecimal tp = Checks.decimal(errs, "takeProfit", req.takeProfit(), false);
      BigDecimal sl = Checks.decimal(errs, "stopLoss", req.stopLoss(), false);
      Checks.digits(errs, spec, "takeProfit", tp);
      Checks.digits(errs, spec, "stopLoss", sl);
      if (price != null) Checks.tpSl(errs, side, tp, sl, price);
      errs.throwIfAny();

      BigDecimal rate = market.liveUsdRate(spec.quoteCcy()).orElseThrow(() -> reject("RATE_STALE", "汇率失效"));
      BigDecimal notional = OrderCalc.notionalUsd(price, lots, spec.contractSize(), rate);
      BigDecimal frozen = OrderCalc.margin(notional, o.leverage).add(OrderCalc.fee(notional, spec.feeRate()));

      List<PositionRow> positions = mapper.openPositions(userId);
      List<OrderRow> pending = mapper.pendingOrders(userId);
      BigDecimal total = notional;
      for (PositionRow p : positions) total = total.add(p.notionalUsd);
      for (OrderRow other : pending) if (!other.id.equals(o.id)) total = total.add(other.notionalUsd);
      if (total.compareTo(positionLimit()) > 0) throw reject("POSITION_LIMIT", "超过持仓上限");
      checkFxLimits(spec, notional, positions, pending, o.id);

      BigDecimal delta = frozen.subtract(o.frozenAmount);
      if (delta.signum() > 0 && delta.compareTo(funds.available(acc, positions)) > 0) throw reject("INSUFFICIENT_BALANCE", "可用余额不足");

      int revision = o.revision + 1;
      mapper.updatePending(o.id, price, lots, tp, sl, frozen, notional, revision);
      if (delta.signum() != 0) {
        LedgerEntryType type = delta.signum() > 0 ? LedgerEntryType.ORDER_FREEZE : LedgerEntryType.ORDER_UNFREEZE;
        post(userId, Bucket.ORDER_FROZEN, delta, type, BIZ_ORDER_MODIFY, o.id + ":" + revision, "改单调整冻结 " + o.symbol);
      }
    });
    events.changed(userId, "orders", "account");
  }

  /** 撤销挂单，释放冻结金额。 */
  void cancel(long userId, long orderId) {
    tx.executeWithoutResult(st -> {
      ledger.lock(userId);
      OrderRow o = mapper.lockPending(userId, orderId);
      if (o == null) throw new BizException("NOT_FOUND", "挂单不存在或已成交、已撤销");
      mapper.markCancelled(o.id);
      post(userId, Bucket.ORDER_FROZEN, o.frozenAmount.negate(), LedgerEntryType.ORDER_UNFREEZE, o.id, "撤单解冻 " + o.symbol);
    });
    events.changed(userId, "orders", "account");
  }

  List<PositionRow> positions(long userId) {
    return mapper.openPositions(userId);
  }

  List<HistoryRow> history(long userId, int offset, int limit) {
    return mapper.history(userId, offset, limit);
  }

  long countHistory(long userId) {
    return mapper.countHistory(userId);
  }

  List<OrderRow> pendingOrders(long userId) {
    return mapper.pendingOrders(userId);
  }

  private void post(long userId, Bucket bucket, BigDecimal amount, LedgerEntryType type, long orderId, String remark) {
    post(userId, bucket, amount, type, BIZ_ORDER, String.valueOf(orderId), remark);
  }

  private void post(long userId, Bucket bucket, BigDecimal amount, LedgerEntryType type, String bizType, String bizId, String remark) {
    if (amount.signum() == 0) return;
    try {
      ledger.apply(new LedgerCommand(userId, bucket, amount, type, bizType, bizId, remark));
    } catch (BizException e) {
      // 可用余额够但现金余额付不起手续费（浮动盈利还没有实现）时会走到这里
      if ("INSUFFICIENT_FUNDS".equals(e.code())) throw reject("INSUFFICIENT_BALANCE", "余额不足");
      throw e;
    }
  }

  private PlaceOrder.Result resultOf(OrderRow o) {
    if ("MARKET".equals(o.orderType)) {
      int digits = market.symbol(o.symbol).map(SymbolSpec::digits).orElse(8);
      return new PlaceOrder.Result("filled", String.valueOf(o.publicNo), o.fillPrice == null ? null : o.fillPrice.setScale(digits, java.math.RoundingMode.HALF_UP).toPlainString());
    }
    return new PlaceOrder.Result("pending", String.valueOf(o.publicNo), null);
  }

  private static BizException reject(String code, String message) {
    return new BizException(code, message);
  }

  private Checked validate(PlaceOrder r) {
    ValidationException.Collector errs = new ValidationException.Collector();
    if (r.clientOrderId() == null || r.clientOrderId().isBlank()) errs.add("clientOrderId", "required");
    else if (r.clientOrderId().length() > 64) errs.add("clientOrderId", "tooLong");

    SymbolSpec spec = r.symbol() == null ? null : market.symbol(r.symbol()).orElse(null);
    if (spec == null) errs.add("symbol", "notFound");

    boolean limit = "limit".equals(r.type());
    if (!limit && !"market".equals(r.type())) errs.add("type", "invalid");
    Side side = "buy".equals(r.side()) ? Side.BUY : "sell".equals(r.side()) ? Side.SELL : null;
    if (side == null) errs.add("side", "invalid");

    BigDecimal lots = Checks.decimal(errs, "lots", r.lots(), true);
    Checks.lots(errs, spec, lots);

    boolean amount = r.amount();
    // mode 只认 lots / amount（大小写不限，不传 = 按手数）；别的值报字段错误，不当成按手数（PR #86 审查）
    if (r.mode() != null && !amount && !"lots".equalsIgnoreCase(r.mode().strip())) errs.add("mode", "invalid");
    BigDecimal margin = null;
    if (amount) {
      // 12/01 按金额：只做市价单（第一版）；本金必填、正数、最多 2 位小数；leverage 不看（服务端按成交价算）
      if (limit) errs.add("type", "amountMarketOnly");
      margin = Checks.decimal(errs, "margin", r.margin(), true);
      if (margin != null && margin.scale() > 2) errs.add("margin", "amountDigits");
    } else {
      // 超过品种上限不在这里报，按拒单原因 LEVERAGE_EXCEEDED 返回（AC-12）
      if (r.leverage() == null) errs.add("leverage", "required");
      else if (r.leverage() < 1) errs.add("leverage", "leverageInteger");
    }

    BigDecimal limitPrice = null;
    if (limit) {
      limitPrice = Checks.decimal(errs, "limitPrice", r.limitPrice(), true);
      Checks.digits(errs, spec, "limitPrice", limitPrice);
    }
    BigDecimal tp = Checks.decimal(errs, "takeProfit", r.takeProfit(), false);
    BigDecimal sl = Checks.decimal(errs, "stopLoss", r.stopLoss(), false);
    Checks.digits(errs, spec, "takeProfit", tp);
    Checks.digits(errs, spec, "stopLoss", sl);
    errs.throwIfAny();
    return new Checked(spec, limit, side, lots, amount ? null : BigDecimal.valueOf(r.leverage()), limitPrice, tp, sl, amount, margin);
  }

  /** 外汇单笔上限的默认值（系统配置没有这一行时用；迁移 V47 写入同样的值） */
  static final BigDecimal FX_MAX_ORDER_DEFAULT = BigDecimal.valueOf(2000);
  /** 一个客户外汇持仓 + 挂单合计上限的默认值 */
  static final BigDecimal FX_MAX_USER_DEFAULT = BigDecimal.valueOf(10000);

  /**
   * 11/30 外汇初始限额（Amos 批准外汇接 biquote 时的安全措施第 3 条）：只管类别 fx 的品种。
   * <ul>
   *   <li>单笔名义价值超过 risk.fx.maxOrderUsd → FX_ORDER_LIMIT，details.limitUsd = 上限；</li>
   *   <li>这个客户所有外汇品种的持仓 + 挂单（改单时不算被改的这一笔）加上这一笔超过 risk.fx.maxUserUsd → FX_USER_LIMIT，
   *       details.limitUsd = 上限、details.remainingUsd = 还能下多少（按分向下取整，不小于 0）。</li>
   * </ul>
   * 12/02 Amos 选 2A：以前两种都报 POSITION_LIMIT（"超过单个账户的持仓上限"），客户看不懂；单客户 300 万上限仍是 POSITION_LIMIT
   */
  private void checkFxLimits(SymbolSpec spec, BigDecimal notional, List<PositionRow> positions, List<OrderRow> pending, Long excludeOrderId) {
    if (!FX_CATEGORY.equals(spec.category())) return;
    BigDecimal maxOrder = config.decimal(ConfigKey.RISK_FX_MAX_ORDER_USD, FX_MAX_ORDER_DEFAULT);
    if (notional.compareTo(maxOrder) > 0) {
      throw new BizException("FX_ORDER_LIMIT", "超过外汇单笔上限", java.util.Map.of("limitUsd", plain(maxOrder)));
    }
    BigDecimal used = fxUsed(positions, pending, excludeOrderId);
    BigDecimal maxUser = config.decimal(ConfigKey.RISK_FX_MAX_USER_USD, FX_MAX_USER_DEFAULT);
    if (used.add(notional).compareTo(maxUser) > 0) {
      BigDecimal room = maxUser.subtract(used).max(BigDecimal.ZERO).setScale(2, java.math.RoundingMode.DOWN);
      throw new BizException("FX_USER_LIMIT", "超过外汇持仓上限", java.util.Map.of("limitUsd", plain(maxUser), "remainingUsd", plain(room)));
    }
  }

  private static String plain(BigDecimal v) {
    return v.signum() == 0 ? "0" : v.stripTrailingZeros().toPlainString();
  }

  /** 这个客户外汇品种的持仓 + 挂单名义价值合计（USD）；excludeOrderId 不算（改单） */
  private BigDecimal fxUsed(List<PositionRow> positions, List<OrderRow> pending, Long excludeOrderId) {
    BigDecimal fx = BigDecimal.ZERO;
    for (PositionRow p : positions) if (isFx(p.symbol)) fx = fx.add(p.notionalUsd);
    for (OrderRow o : pending) if (!o.id.equals(excludeOrderId) && isFx(o.symbol)) fx = fx.add(o.notionalUsd);
    return fx;
  }

  /** 外汇限额（给客户端提前显示，12/02）：单笔上限、持仓合计上限、已经用了多少（持仓 + 挂单，USD） */
  record FxLimits(BigDecimal maxOrderUsd, BigDecimal maxUserUsd, BigDecimal usedUsd) {}

  FxLimits fxLimits(long userId) {
    return new FxLimits(config.decimal(ConfigKey.RISK_FX_MAX_ORDER_USD, FX_MAX_ORDER_DEFAULT), config.decimal(ConfigKey.RISK_FX_MAX_USER_USD, FX_MAX_USER_DEFAULT),
        fxUsed(mapper.openPositions(userId), mapper.pendingOrders(userId), null));
  }

  static final String FX_CATEGORY = "fx";

  private boolean isFx(String symbol) {
    return market.symbol(symbol).map(s -> FX_CATEGORY.equals(s.category())).orElse(false);
  }

  /** 单个客户的持仓上限：风控页改的值优先（S16c），没有时用 application.yml */
  private BigDecimal positionLimit() {
    return config.decimal(ConfigKey.RISK_PER_USER_LIMIT, props.positionLimitUsd());
  }
}
