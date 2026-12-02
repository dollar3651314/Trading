/**
 * 接口错误。页面只显示 reason 对应的文案（i18n 键 errors.<reason>），不显示错误代码。
 *
 * 后端出错时统一返回 `{code, message, fields:[{field, code}]}`（`common.web.ApiError`）。
 * `fromServer` 把后端错误码和字段错误码换成这里的 reason 和翻译键；后端新增错误码时：
 * 在 SERVER_CODES / FIELD_CODES 里加映射，并在 zh-CN.json、en.json 加翻译（errors.test.ts 检查都有翻译）。
 */
import type { OrderRejectReason } from './types';

export type ApiErrorReason =
  | 'network'
  | 'server'
  | 'timeout'
  | 'unauthorized'
  | 'securityLogout'
  | 'invalidCredentials'
  | 'accountLocked'
  | 'accountFrozen'
  | 'emailTaken'
  | 'codeInvalid'
  | 'codeTooFrequent'
  | 'rateLimited'
  | 'passwordWrong'
  | 'kycRequired'
  | 'kycPending'
  | 'kycApproved'
  | 'docNumberUsed'
  | 'profileLocked'
  | 'whitelistFull'
  | 'whitelistDuplicate'
  | 'notWhitelisted'
  | 'whitelistNotActive'
  | 'withdrawNotCancellable'
  | 'withdrawInvalid'
  | 'withdrawBelowMin'
  | 'withdrawAboveMax'
  | 'withdrawDailyLimit'
  | 'withdrawInsufficient'
  | 'walletNotReady'
  | 'walletUnavailable'
  | 'networkClosed'
  | 'notFound'
  | 'amountBelowMargin'
  | 'fxOrderLimit'
  | 'fxUserLimit'
  | 'marginInsufficient'
  | 'quoteUnavailable'
  | 'validationFailed'
  | 'badRequest'
  | 'forbidden'
  | 'fileTooLarge'
  | 'telegramOnly'
  | 'tgWithdrawDisabled'
  | 'pinWrong'
  | 'pinLocked'
  | 'pinNotSet'
  | 'pinKeypadExpired'
  | 'pinAlreadySet'
  | 'withdrawFrozen'
  | 'withdrawHold'
  | 'tgDailyLimit'
  | 'noEmail'
  | 'recoveryOpen'
  | 'recoveryPaused'
  | 'recoveryNotDisputed'
  | 'hasEmail'
  | 'notTgAccount'
  | 'captchaInvalid'
  | 'notSelfFrozen'
  | OrderRejectReason;

export class ApiError extends Error {
  readonly reason: ApiErrorReason;
  /** 字段级错误：键是字段名，值是 i18n 键（用于一次显示全部错误） */
  readonly fieldErrors?: Record<string, string[]>;
  /** HTTP 状态码（真实接口才有） */
  readonly status?: number;
  /** 操作太频繁时还要等多少秒（后端 429 的 cooldownSeconds，例如验证码 60 秒内重发） */
  readonly cooldownSeconds?: number;

  /** 业务错误带的数值（后端 details，例如外汇限额的 limitUsd、remainingUsd） */
  details?: Record<string, string>;

  constructor(reason: ApiErrorReason, fieldErrors?: Record<string, string[]>, status?: number, cooldownSeconds?: number) {
    super(reason);
    this.name = 'ApiError';
    this.reason = reason;
    this.fieldErrors = fieldErrors;
    this.status = status;
    this.cooldownSeconds = cooldownSeconds;
  }
}

export function isApiError(e: unknown): e is ApiError {
  return e instanceof ApiError;
}

/**
 * 把任意错误转换成 i18n 键。字段校验失败（validationFailed）且页面没有逐个字段显示时，显示第一个字段错误的原因。
 */
/** 充值地址暂不可用（后端 WALLET_NOT_READY：服务器还没有配置这条链的 xpub，例如测试环境没接测试网）：页面显示"暂未开通"，不显示成加载失败 */
export function isWalletNotReady(e: unknown): boolean {
  return e instanceof ApiError && e.reason === 'walletNotReady';
}

export function errorKey(e: unknown): string {
  if (!isApiError(e)) return 'errors.server';
  if (e.reason === 'validationFailed' && e.fieldErrors) {
    const first = Object.values(e.fieldErrors).flat()[0];
    if (first) return first;
  }
  return `errors.${e.reason}`;
}

// ---------- 后端错误码 → reason ----------

/** 后端业务错误码（`BizException`、`GlobalExceptionHandler`）对应的 reason */
export const SERVER_CODES: Record<string, ApiErrorReason> = {
  UNAUTHORIZED: 'unauthorized',
  // 验收反馈 1b：会话因为安全事件作废了（回机器人点「重新授权」）
  SECURITY_LOGOUT: 'securityLogout',
  // 第一阶段只走 Telegram（TB-33）：注册、邮箱登录、忘记密码关闭
  TELEGRAM_ONLY: 'telegramOnly',
  // TB-1：Telegram 账户提现默认关（第 4 批验收后打开）
  TG_WITHDRAW_DISABLED: 'tgWithdrawDisabled',
  // 提现密码和 TG 提现规则（第 4 批）
  PIN_WRONG: 'pinWrong',
  PIN_LOCKED: 'pinLocked',
  PIN_NOT_SET: 'pinNotSet',
  PIN_KEYPAD_EXPIRED: 'pinKeypadExpired',
  PIN_ALREADY_SET: 'pinAlreadySet',
  WITHDRAW_FROZEN: 'withdrawFrozen',
  WITHDRAW_HOLD: 'withdrawHold',
  TG_DAILY_LIMIT: 'tgDailyLimit',
  NO_EMAIL: 'noEmail',
  // 找回申请（第 4 批 4b）
  RECOVERY_OPEN: 'recoveryOpen',
  // 第 6 批 TB-38：暂停受理人工申请
  RECOVERY_PAUSED: 'recoveryPaused',
  RECOVERY_NOT_DISPUTED: 'recoveryNotDisputed',
  HAS_EMAIL: 'hasEmail',
  NOT_TG_ACCOUNT: 'notTgAccount',
  // 申请冻结提现、自助解冻（第 4 批 4c）
  CAPTCHA_INVALID: 'captchaInvalid',
  NOT_SELF_FROZEN: 'notSelfFrozen',
  USER_FROZEN: 'accountFrozen',
  FORBIDDEN: 'forbidden',
  LOGIN_LOCKED: 'accountLocked',
  INVALID_CREDENTIALS: 'invalidCredentials',
  CODE_TOO_FREQUENT: 'codeTooFrequent',
  // 通用限流（P-05）：按 IP、按客户的交易和资金写操作超限，或 Nginx 外层限流；429 带 cooldownSeconds 和 Retry-After
  RATE_LIMITED: 'rateLimited',
  CODE_INVALID: 'codeInvalid',
  EMAIL_TAKEN: 'emailTaken',
  CURRENT_PASSWORD_WRONG: 'passwordWrong',
  NOT_FOUND: 'notFound',
  USER_NOT_FOUND: 'notFound',
  ACCOUNT_NOT_FOUND: 'notFound',
  SYMBOL_NOT_FOUND: 'notFound',
  PROFILE_LOCKED: 'profileLocked',
  KYC_PENDING: 'kycPending',
  KYC_APPROVED: 'kycApproved',
  DOC_NUMBER_USED: 'docNumberUsed',
  KYC_REQUIRED: 'kycRequired',
  // 下单（AC-12）
  TRADING_CLOSED: 'tradingClosed',
  SYMBOL_PAUSED: 'symbolPaused',
  // 第 3 批：报价源没有"交易用途"授权，只显示不开仓（TQ-11 A）
  SYMBOL_NOT_TRADABLE: 'symbolNotTradable',
  GLOBAL_PAUSED: 'globalPaused',
  RATE_STALE: 'rateStale',
  QUOTE_UNAVAILABLE: 'quoteUnavailable',
  LEVERAGE_EXCEEDED: 'leverageExceeded',
  POSITION_LIMIT: 'positionLimit',
  // 12/01 按金额：下单金额小于本金
  AMOUNT_BELOW_MARGIN: 'amountBelowMargin',
  // 12/02 外汇限额（以前都是 POSITION_LIMIT）
  FX_ORDER_LIMIT: 'fxOrderLimit',
  FX_USER_LIMIT: 'fxUserLimit',
  INSUFFICIENT_BALANCE: 'insufficientBalance',
  INSUFFICIENT_FUNDS: 'marginInsufficient',
  MARGIN_INSUFFICIENT: 'marginInsufficient',
  // 钱包
  WALLET_NOT_READY: 'walletNotReady',
  WALLET_UNAVAILABLE: 'walletUnavailable',
  NETWORK_CLOSED: 'networkClosed',
  WHITELIST_FULL: 'whitelistFull',
  WHITELIST_DUPLICATE: 'whitelistDuplicate',
  NOT_WHITELISTED: 'notWhitelisted',
  WHITELIST_NOT_ACTIVE: 'whitelistNotActive',
  AMOUNT_BELOW_MIN: 'withdrawBelowMin',
  AMOUNT_ABOVE_MAX: 'withdrawAboveMax',
  DAILY_LIMIT_EXCEEDED: 'withdrawDailyLimit',
  WITHDRAW_NOT_CANCELLABLE: 'withdrawNotCancellable',
  // 通用
  VALIDATION_FAILED: 'validationFailed',
  BAD_REQUEST: 'badRequest',
  METHOD_NOT_ALLOWED: 'badRequest',
  TIMEFRAME_INVALID: 'badRequest',
  FILE_TOO_LARGE: 'fileTooLarge',
  INTERNAL_ERROR: 'server',
};

/**
 * 字段错误码 → 翻译键。后端的字段错误码有两种写法（认证、资料、KYC 用大写下划线，交易、钱包、通知用和翻译键相同的小驼峰），
 * 按"字段名|错误码"优先、其次只按错误码查；查不到的显示"内容不正确"。
 */
export const FIELD_CODES: Record<string, string> = {
  // 按字段区分的
  'label|tooLong': 'validation.labelTooLong',
  'label|TOO_LONG': 'validation.labelTooLong',
  'firstName|TOO_LONG': 'validation.nameTooLong',
  'middleName|TOO_LONG': 'validation.nameTooLong',
  'lastName|TOO_LONG': 'validation.nameTooLong',
  'symbol|notFound': 'errors.notFound',
  // 大写下划线（account 模块）
  REQUIRED: 'validation.required',
  EMAIL_INVALID: 'validation.emailFormat',
  CODE_FORMAT: 'validation.codeFormat',
  PASSWORD_LENGTH: 'validation.passwordLength',
  PASSWORD_MIX: 'validation.passwordMix',
  TOO_LONG: 'validation.tooLong',
  BIRTH_DATE_INVALID: 'validation.dateInvalid',
  NATIONALITY_INVALID: 'validation.nationalityInvalid',
  DOC_TYPE_INVALID: 'validation.docTypeInvalid',
  DOC_NUMBER_INVALID: 'validation.docNumberInvalid',
  FILE_TOO_LARGE: 'validation.fileSize',
  FILE_TYPE_INVALID: 'validation.fileType',
  // 小驼峰（trading、wallet、notification 模块，和翻译键同名）
  required: 'validation.required',
  tooLong: 'validation.tooLong',
  invalid: 'validation.invalid',
  notFound: 'errors.notFound',
  positiveNumber: 'validation.positiveNumber',
  lotsMin: 'validation.lotsMin',
  lotsMax: 'validation.lotsMax',
  lotsStep: 'validation.lotsStep',
  // 部分平仓（体验优化 1021 UX-6）：超过持仓手数、剩下的会小于最小手数
  closeLotsMax: 'validation.closeLotsMax',
  closeRemainMin: 'validation.closeRemainMin',
  leverageInteger: 'validation.leverageInteger',
  // 提现密码（第 4 批）
  pinLength: 'validation.pinLength',
  pinMismatch: 'validation.pinMismatch',
  pinTooSimple: 'validation.pinTooSimple',
  priceDigits: 'validation.priceDigits',
  tpBuy: 'validation.tpBuy',
  tpSell: 'validation.tpSell',
  slBuy: 'validation.slBuy',
  slSell: 'validation.slSell',
  amountDigits: 'validation.amountDigits',
  addressInvalid: 'validation.addressInvalid',
  selectAddress: 'validation.selectAddress',
};

export interface ServerErrorBody {
  code?: string;
  message?: string;
  fields?: Array<{ field?: string; code?: string }>;
  /** 只在"操作太频繁"（429）时有：还要等多少秒 */
  cooldownSeconds?: number;
  /** 业务错误带的数值（12/02：外汇限额） */
  details?: Record<string, unknown>;
}

/** 合法的冷却秒数（正整数）才用，否则当成没有 */
export function validCooldown(v: unknown): number | undefined {
  return typeof v === 'number' && Number.isFinite(v) && v > 0 ? Math.ceil(v) : undefined;
}

export interface ServerErrorOptions {
  /** 这个接口特有的错误码含义（例如提现的 INSUFFICIENT_BALANCE 是"超过可提金额"） */
  codes?: Record<string, ApiErrorReason>;
  /** 后端字段名 → 页面表单字段名（例如改密码的 currentPassword → current） */
  fieldNames?: Record<string, string>;
  /** 业务错误同时标在某个字段上（例如验证码错误标在验证码输入框） */
  codeFields?: Record<string, string>;
}

/** 把后端的错误响应换成 ApiError */
export function fromServer(status: number, body: ServerErrorBody | undefined, opt: ServerErrorOptions = {}): ApiError {
  const code = body?.code ?? '';
  const reason: ApiErrorReason =
    opt.codes?.[code] ?? SERVER_CODES[code] ?? (status === 401 ? 'unauthorized' : status === 403 ? 'forbidden' : status === 404 ? 'notFound' : status === 429 ? 'rateLimited' : status >= 500 || status === 0 ? 'server' : 'badRequest');

  let fieldErrors: Record<string, string[]> | undefined;
  const add = (field: string, key: string) => {
    fieldErrors ??= {};
    const list = (fieldErrors[field] ??= []);
    if (!list.includes(key)) list.push(key);
  };
  for (const f of body?.fields ?? []) {
    if (!f.field) continue;
    const field = opt.fieldNames?.[f.field] ?? f.field;
    const c = f.code ?? '';
    add(field, FIELD_CODES[`${f.field}|${c}`] ?? FIELD_CODES[c] ?? 'validation.invalid');
  }
  const onField = opt.codeFields?.[code];
  if (onField) add(onField, `errors.${reason}`);
  const err = new ApiError(reason, fieldErrors, status, validCooldown(body?.cooldownSeconds));
  if (body?.details && typeof body.details === 'object') {
    const d: Record<string, string> = {};
    for (const [k, v] of Object.entries(body.details)) if (typeof v === 'string' && /^\d+(\.\d+)?$/.test(v)) d[k] = v;
    if (Object.keys(d).length) err.details = d;
  }
  return err;
}

/** 金额文字：千分位，整数不带小数，否则 2 位 */
function usd(v: string | undefined): string {
  const n = Number(v);
  if (!Number.isFinite(n)) return '—';
  return n.toLocaleString('en-US', { minimumFractionDigits: Number.isInteger(n) ? 0 : 2, maximumFractionDigits: 2 });
}

/**
 * 出错原因的文字：外汇限额（12/02）带上限和还能下多少（"外汇单笔最多 2,000 USD" / "外汇持仓合计最多 10,000 USD，还可以下 X USD"），
 * 后端没带数值时用不带数的说法；其他照 errorKey
 */
export function errorText(t: (k: string, o?: Record<string, unknown>) => string, e: unknown): string {
  if (isApiError(e) && (e.reason === 'fxOrderLimit' || e.reason === 'fxUserLimit')) {
    const d = e.details ?? {};
    if (e.reason === 'fxOrderLimit') return d.limitUsd ? t('errors.fxOrderLimitN', { limit: usd(d.limitUsd) }) : t('errors.fxOrderLimit');
    return d.limitUsd && d.remainingUsd ? t('errors.fxUserLimitN', { limit: usd(d.limitUsd), room: usd(d.remainingUsd) }) : t('errors.fxUserLimit');
  }
  return t(errorKey(e));
}
