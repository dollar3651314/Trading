/**
 * 内存模拟数据库：页面上的操作会真实修改这里的数据（刷新浏览器后恢复初始值）。
 * 数据刻意包含：超过一页的数量、大额和多位小数、超长名称、中文名、含 <b> 的名称（规则 C50）。
 */
import type {
  AdminUser,
  AmountRiskOverview,
  AuditLog,
  Chain,
  ClosedPosition,
  CustomerSummary,
  Deposit,
  FxRate,
  Holiday,
  KycApplication,
  NotifyRecord,
  NotifyTemplate,
  Order,
  PendingOrder,
  Position,
  ReconItem,
  RiskEvent,
  RiskSettings,
  Role,
  SymbolExposure,
  SystemConfig,
  HotWalletBalance,
  TaskItem,
  TradingParams,
  TradingSession,
  TradingSymbol,
  Withdrawal,
} from '../../api/types';
import { ALL_PERMISSION_CODES, type PermissionCode } from '../../config/permissions';
import { subtractAmounts } from '../../utils/money';
import { buildSessions, buildSymbols } from './symbols';
import {
  CHINESE_NAMES,
  EMAIL_DOMAINS,
  NATIONALITIES,
  createRng,
  evmAddress,
  minutesAgo,
  tronAddress,
} from './seed';

/**
 * 对外编号（订单、持仓、挂单、出金、入金）：和后端 common/id/Snowflake 同一格式的雪花 ID 字符串
 * （41 位毫秒时间从 2026-01-01 起 + 节点号 1 + 12 位序号）。超过 JavaScript 安全整数，只用 BigInt 生成、一律当字符串（v2 第 11.4 节）。
 * 原型数据固定在 2026-10-14，编号也固定，刷新后不变。
 */
export function mockNo(minutesBefore: number, seq: number): string {
  const ms = Date.UTC(2026, 9, 14, 8, 0, 0) - minutesBefore * 60_000 - Date.UTC(2026, 0, 1);
  return ((BigInt(ms) << 22n) | (1n << 12n) | BigInt(seq & 0xfff)).toString();
}

const rng = createRng(20261014);

const pinyin = [
  'zhangsan', 'liwei88', 'wangwu', 'chenxiao', 'zhaomin', 'liuyang', 'sunlei', 'zhouting', 'wuhaotian', 'zhengshuang',
  'ouyang.nana', 'test.b', 'alexandria.kw', 'huangxm', 'mali', 'yangyang', 'linzq', 'hejing', 'gaofeng', 'luolin',
  'liangsc', 'xiett', 'hanxue', 'tangyr', 'fengcc', 'caoyu', 'pengyy', 'zengxx', 'lvym', 'sufei',
  'lucas.martin', 'jiangxin', 'caiwj', 'jiabaoyu', 'dingyi', 'weilai', 'xuebing', 'yezi', 'simacf', 'yuhuanshui',
  'panduola', 'duziteng', 'diana.p', 'xiayu', 'zhongnan', 'wangyang', 'tiantian', 'renyy', 'jiangzy', 'fanbb',
  'fangyuan', 'shilei', 'yaochen', 'tanyl', 'liaofan', 'xiongda', 'jinlili',
];

// ---------------- 客户 ----------------
export const customers: CustomerSummary[] = CHINESE_NAMES.map((name, i) => {
  const kycCycle: CustomerSummary['kycStatus'][] = ['approved', 'approved', 'pending', 'none', 'approved', 'rejected', 'approved'];
  return {
    id: 100482 + i * 7,
    name,
    email: `${pinyin[i] ?? 'user' + i}@${i < 8 ? ['qq.com', '163.com', 'foxmail.com', '126.com', 'outlook.com', 'sina.com', 'qq.com', '163.com'][i] : rng.pick(EMAIL_DOMAINS)}`,
    nationality: rng.pick(NATIONALITIES),
    status: i === 6 || i === 21 || i === 40 ? 'frozen' : 'active',
    kycStatus: i < 3 ? 'approved' : kycCycle[i % kycCycle.length],
    balance: i === 0 ? '6820.40' : i === 12 ? '1250000.75' : i === 35 ? '0.00' : rng.amount(0, 48000),
    openPositions: i === 0 ? 1 : rng.int(0, 6),
    registeredAt: minutesAgo(60 * 24 * (i === 0 ? 30 : rng.int(1, 300)) + rng.int(0, 600)),
    lastLoginAt: i % 9 === 8 ? null : minutesAgo(rng.int(5, 60 * 24 * 7)),
  };
});

// 今天注册的 6 个（仪表盘"今日注册"）
customers.slice(-6).forEach((c, i) => {
  c.registeredAt = minutesAgo(30 + i * 85);
  c.kycStatus = 'none';
  c.openPositions = 0;
});

export const customerById = (id: number) => customers.find((c) => c.id === id);

/**
 * 后台编辑过的客户资料（v2 E1）：没编辑过的客户按姓名拆出名和姓（getCustomer 里），编辑后以这里为准。
 */
export const customerProfiles = new Map<number, { firstName: string; middleName: string; lastName: string; birthDate: string }>();

/** 最近登录 IP（v2 E6，示意：文档用的保留地址段）；从没登录过的客户为空 */
export const lastLoginIpOf = (c: CustomerSummary): string | null => (c.lastLoginAt ? `203.0.113.${(c.id * 7) % 250}` : null);

// ---------------- KYC ----------------
export const kycApplications: KycApplication[] = customers
  .filter((c) => c.kycStatus !== 'none')
  .map((c, i): KycApplication => {
    const status = c.kycStatus as KycApplication['status'];
    const passport = c.nationality !== 'CN';
    return {
      id: `KYC-${String(20261000 + i * 13)}`,
      customerId: c.id,
      name: c.name,
      email: c.email,
      nationality: c.nationality,
      birthDate: `19${rng.int(70, 99)}-${String(rng.int(1, 12)).padStart(2, '0')}-${String(rng.int(1, 28)).padStart(2, '0')}`,
      docType: passport ? 'passport' : 'id_card',
      docNumber: passport ? `E${rng.int(1000, 9999)}****${rng.int(10, 99)}` : `4403${rng.int(10, 99)}**********${rng.int(1000, 9999)}`.slice(0, 18),
      status,
      submittedAt: minutesAgo(status === 'pending' ? rng.int(20, 60 * 20) : rng.int(60 * 24, 60 * 24 * 60)),
      reviewer: status === 'pending' ? null : rng.pick(['李娜', '赵强']),
      reviewedAt: status === 'pending' ? null : minutesAgo(rng.int(60 * 2, 60 * 24 * 20)),
      rejectReason: status === 'rejected' ? rng.pick(['证件照片模糊，无法辨认证件号', '手持自拍与证件照不是同一人', '证件已过期']) : null,
    };
  })
  .sort((a, b) => (a.submittedAt < b.submittedAt ? 1 : -1));

// ---------------- 入金 ----------------
const chains: Chain[] = ['TRC20', 'TRC20', 'TRC20', 'ERC20', 'BSC'];
const requiredConf: Record<Chain, number> = { ERC20: 12, TRC20: 19, BSC: 15 };

export const deposits: Deposit[] = Array.from({ length: 46 }, (_, i) => {
  const c = customers[(i * 5) % (customers.length - 6)];
  const chain = rng.pick(chains);
  const status: Deposit['status'] = i < 3 ? 'confirming' : i === 7 ? 'ignored' : i === 15 ? 'reversed' : 'credited';
  const req = requiredConf[chain];
  const detected = rng.int(10 + i * 50, 60 + i * 60);
  return {
    id: mockNo(i * 180, 900 - i),
    customerId: c.id,
    customerName: c.name,
    email: c.email,
    chain,
    txHash: chain === 'TRC20' ? rng.hex(64) : '0x' + rng.hex(64),
    amount: i === 4 ? '120000.000000' : i === 0 ? '12000.00' : rng.amount(50, 30000, rng.bool(0.3) ? 6 : 2),
    confirmations: status === 'confirming' ? rng.int(1, req - 1) : req + rng.int(0, 400),
    requiredConfirmations: req,
    status,
    detectedAt: minutesAgo(detected),
    creditedAt: status === 'credited' || status === 'reversed' ? minutesAgo(detected - 3) : null,
  };
});

// ---------------- 出金 ----------------
interface WdSeed {
  ci: number;
  amount: string;
  chain: Chain;
  status: Withdrawal['status'];
  ago: number;
  first?: boolean;
  delay?: number;
}

const wdSeeds: WdSeed[] = [
  { ci: 0, amount: '5000.00', chain: 'TRC20', status: 'pending', ago: 428, first: true },
  { ci: 1, amount: '800.00', chain: 'BSC', status: 'pending', ago: 435 },
  { ci: 2, amount: '12000.00', chain: 'ERC20', status: 'delayed', ago: 939, delay: 135 },
  { ci: 3, amount: '2350.00', chain: 'TRC20', status: 'pending', ago: 453 },
  { ci: 4, amount: '1200.00', chain: 'TRC20', status: 'pending', ago: 470 },
  { ci: 5, amount: '4500.00', chain: 'BSC', status: 'delayed', ago: 742, delay: 292 },
  { ci: 6, amount: '680.00', chain: 'TRC20', status: 'pending', ago: 544 },
  { ci: 7, amount: '3000.00', chain: 'ERC20', status: 'pending', ago: 568 },
  { ci: 8, amount: '1500.00', chain: 'TRC20', status: 'pending', ago: 590, first: true },
  { ci: 9, amount: '920.00', chain: 'BSC', status: 'pending', ago: 612 },
  { ci: 10, amount: '1100.00', chain: 'TRC20', status: 'pending', ago: 640 },
  { ci: 11, amount: '600.00', chain: 'TRC20', status: 'pending', ago: 700 },
  { ci: 12, amount: '880.00', chain: 'ERC20', status: 'pending', ago: 760 },
  { ci: 13, amount: '400.00', chain: 'TRC20', status: 'pending', ago: 790 },
  { ci: 14, amount: '4500.00', chain: 'TRC20', status: 'delayed', ago: 520, delay: 318 },
  { ci: 15, amount: '1260.00', chain: 'TRC20', status: 'cooling', ago: 35 },
  { ci: 16, amount: '500.00', chain: 'BSC', status: 'cooling', ago: 48 },
  { ci: 17, amount: '1000.00', chain: 'TRC20', status: 'cooling', ago: 66 },
  { ci: 18, amount: '700.00', chain: 'ERC20', status: 'cooling', ago: 80 },
  { ci: 19, amount: '800.00', chain: 'TRC20', status: 'cooling', ago: 102 },
  { ci: 20, amount: '9800.00', chain: 'TRC20', status: 'completed', ago: 300 },
  { ci: 22, amount: '2000.00', chain: 'BSC', status: 'completed', ago: 330 },
  { ci: 23, amount: '3500.00', chain: 'ERC20', status: 'completed', ago: 360 },
  { ci: 24, amount: '1550.00', chain: 'TRC20', status: 'completed', ago: 380 },
  { ci: 25, amount: '3000.00', chain: 'TRC20', status: 'completed', ago: 420 },
  { ci: 26, amount: '2000.00', chain: 'TRC20', status: 'completed', ago: 455 },
  { ci: 27, amount: '1000.00', chain: 'BSC', status: 'completed', ago: 480 },
  { ci: 28, amount: '2500.00', chain: 'ERC20', status: 'completed', ago: 500 },
  { ci: 29, amount: '1500.00', chain: 'TRC20', status: 'completed', ago: 560 },
  { ci: 30, amount: '660.00', chain: 'TRC20', status: 'broadcasting', ago: 210 },
  { ci: 31, amount: '15.00', chain: 'TRC20', status: 'rejected', ago: 1600 },
  { ci: 32, amount: '7000.00', chain: 'ERC20', status: 'cancelled', ago: 2100 },
  { ci: 33, amount: '250.00', chain: 'BSC', status: 'failed', ago: 1900 },
];

export const withdrawals: Withdrawal[] = wdSeeds.map((s, i) => {
  const c = customers[s.ci];
  const addr = s.chain === 'TRC20' ? tronAddress(rng) : evmAddress(rng);
  return {
    id: mockNo(i * 47, 318 - i),
    customerId: c.id,
    customerName: c.name,
    email: c.email,
    amount: s.amount,
    fee: s.chain === 'ERC20' ? '5.00' : '1.00',
    chain: s.chain,
    address: addr,
    firstUse: !!s.first,
    whitelistAddedAt: s.first ? '2026-10-12 08:30:00' : minutesAgo(60 * 24 * rng.int(5, 90)),
    status: s.status,
    delayRemainingMinutes: s.delay ?? null,
    submittedAt: minutesAgo(s.ago),
    reviewer: ['delayed', 'completed', 'broadcasting', 'rejected', 'cancelled', 'failed'].includes(s.status) ? '李娜' : null,
    reason:
      s.status === 'rejected'
        ? '提现地址与入金来源不一致，请客户补充说明'
        : s.status === 'cancelled'
          ? '客户来电称账户被盗，紧急取消'
          : s.status === 'failed'
            ? '广播失败：节点返回 nonce too low，已自动退款'
            : null,
    txHash: s.status === 'completed' ? (s.chain === 'TRC20' ? rng.hex(64) : '0x' + rng.hex(64)) : null,
  };
});

// v2 自动审批原型（内部文档）补的 6 笔小额出金：自动通过的、冷静期预判通过的（含金额正好等于上限的）、
// 总开关关闭时本可以自动通过的、第 1 版时自动通过后上链失败的。客户挑 KYC 已通过、注册满 14 天、有入金、还没有出金的，规则判定才前后一致。
// 用单独的随机数，不影响上面和后面数据的生成顺序。判定记录在 ./autoApprove.ts
const autoRng = createRng(20261017);
/** 注册天数：和模拟层出金详情的"注册时长"同一算法 */
export function registeredDaysOf(c: CustomerSummary): number {
  if (c.id === 100482) return 30;
  return Math.max(1, Math.round((Date.UTC(2026, 9, 14) - Date.parse(c.registeredAt.replace(' ', 'T') + 'Z')) / 86_400_000));
}
const autoCustomers = customers
  .filter((c) => c.kycStatus === 'approved' && registeredDaysOf(c) >= 14 && deposits.some((d) => d.customerId === c.id && d.status === 'credited'))
  .filter((c) => !withdrawals.some((w) => w.customerId === c.id));
const autoSeeds: Omit<WdSeed, 'ci'>[] = [
  { amount: '320.00', chain: 'TRC20', status: 'completed', ago: 260 },
  { amount: '180.00', chain: 'BSC', status: 'broadcasting', ago: 140 },
  { amount: '450.00', chain: 'TRC20', status: 'cooling', ago: 25 },
  { amount: '260.00', chain: 'TRC20', status: 'pending', ago: 560 },
  { amount: '500.00', chain: 'TRC20', status: 'cooling', ago: 52 },
  { amount: '260.00', chain: 'BSC', status: 'failed', ago: 1880 },
];
/** 这几笔出金的客户 ID（顺序同 autoSeeds；第 7 个是下面 R13 那笔的客户） */
export const autoSeedCustomerIds: number[] = [];
autoSeeds.forEach((s, i) => {
  const c = autoCustomers[i];
  if (!c) return;
  autoSeedCustomerIds.push(c.id);
  withdrawals.push({
    id: mockNo(s.ago + 3, 3000 + i),
    customerId: c.id,
    customerName: c.name,
    email: c.email,
    amount: s.amount,
    fee: s.chain === 'BSC' ? '0.50' : '1.00',
    chain: s.chain,
    address: s.chain === 'TRC20' ? tronAddress(autoRng) : evmAddress(autoRng),
    firstUse: false,
    whitelistAddedAt: minutesAgo(60 * 24 * autoRng.int(20, 60)),
    status: s.status,
    delayRemainingMinutes: null,
    submittedAt: minutesAgo(s.ago),
    reviewer: null,
    reason: s.status === 'failed' ? '广播失败：节点明确拒绝 3 次，已自动退款' : null,
    txHash: s.status === 'completed' ? autoRng.hex(64) : null,
  });
});

// v1.2 R13 盈利客户（负责人 2026-10-18）补的 1 笔：待审核 300 USDT，只触发 R13（判定记录在 ./autoApprove.ts 的 x: 6）。
// 上面挑客户的条件（注册满 14 天）已经没有剩下的客户，这里放宽到注册满 7 天（R7 的默认值），仍然要 KYC 已通过、有入金、还没有出金。
// 放在上面 6 笔之后、用同一个随机数接着取，不影响前面已有数据的生成。
const r13Customer = customers.find(
  (c) => c.kycStatus === 'approved' && registeredDaysOf(c) >= 7 && deposits.some((d) => d.customerId === c.id && d.status === 'credited') && !withdrawals.some((w) => w.customerId === c.id),
);
if (r13Customer) {
  autoSeedCustomerIds.push(r13Customer.id);
  withdrawals.push({
    id: mockNo(503, 3006),
    customerId: r13Customer.id,
    customerName: r13Customer.name,
    email: r13Customer.email,
    amount: '300.00',
    fee: '1.00',
    chain: 'TRC20',
    address: tronAddress(autoRng),
    firstUse: false,
    whitelistAddedAt: minutesAgo(60 * 24 * 6),
    status: 'pending',
    delayRemainingMinutes: null,
    submittedAt: minutesAgo(500),
    reviewer: null,
    reason: null,
    txHash: null,
  });
}

// 以前已完成的出金（2026-10-17 补，修正原型演示数据前后不一致）：firstUse = false 表示这个客户以前往这个地址成功提现过（和后端 first_use 同一口径），
// 以前没有这几笔，规则判定 R4"此前已完成提现 N 笔"和出金详情的"最近出金：无"对不上。这里补上：
// - 地址不是第一次用的：往同一个地址补 1～2 笔；
// - 新地址首次提现（firstUse = true）：往另一个地址补 1 笔（不是第一笔提现，但这个地址没成功提现过）；
// - FIRST_EVER 里的客户是第一笔提现，不补（并把 firstUse 改成 true）。
// 都在 6 天以前，金额是累计入金的一成左右；用单独的随机数，不影响其他数据。默认的"进行中"筛选看不到它们。
const histRng = createRng(20261018);
/** 第一笔提现的客户（customers 下标）：规则判定里 R4 未通过 */
const FIRST_EVER = new Set([8, 31]);
const creditedOf = (customerId: number) =>
  customerId === 100482 ? 20000 : deposits.filter((d) => d.customerId === customerId && d.status === 'credited').reduce((s, d) => s + Number(d.amount), 0);
const history: Withdrawal[] = [];
withdrawals.forEach((w, i) => {
  if (FIRST_EVER.has(customers.findIndex((c) => c.id === w.customerId))) {
    w.firstUse = true;
    return;
  }
  const n = w.firstUse ? 1 : histRng.int(1, 2);
  const amount = Math.max(50, Math.floor((creditedOf(w.customerId) * 0.1) / 10) * 10).toFixed(2);
  for (let k = 0; k < n; k++) {
    const ago = 60 * 24 * (6 + histRng.int(0, 20) + k * 9) + histRng.int(0, 600);
    history.push({
      ...w,
      id: mockNo(ago, 3500 + i * 3 + k),
      amount,
      address: w.firstUse ? (w.chain === 'TRC20' ? tronAddress(histRng) : evmAddress(histRng)) : w.address,
      firstUse: false,
      status: 'completed',
      delayRemainingMinutes: null,
      submittedAt: minutesAgo(ago),
      reviewer: '李娜',
      reason: null,
      txHash: w.chain === 'TRC20' ? histRng.hex(64) : '0x' + histRng.hex(64),
    });
  }
});
withdrawals.push(...history);

// ---------------- 对账（字段和问题类型按后端，后台方案第 8 节） ----------------
export const reconItems: ReconItem[] = [
  { type: 'deposit_ledger_mismatch', ref: 'DEPOSIT:41207', expected: '2000', actual: '1999.99', detail: '充值记录的金额和账本入账不一致', status: 'open' },
  { type: 'suspense_open', ref: '17', expected: '0', actual: '2019.45', detail: '充值冲正时余额不够扣的差额，待处理（充值 #41188）', status: 'open' },
  { type: 'deposit_unknown_credit', ref: 'DEPOSIT:40990', expected: '0', actual: '88', detail: '账本里有充值入账，钱包里没有对应的链上充值', status: 'open' },
  { type: 'withdraw_frozen_mismatch', ref: '100482', expected: '5000', actual: '5200', detail: '账户的提现冻结应该等于进行中的提现合计', status: 'open' },
  { type: 'deposit_not_on_chain', ref: 'DEPOSIT:40871', expected: '300', actual: '0', detail: '入账时的区块哈希和链上现在的不一致', status: 'resolved' },
  { type: 'withdraw_ledger_mismatch', ref: '30112', expected: '45000.123456', actual: '45000.12', detail: '提现的账本记录和状态不一致', status: 'resolved' },
  { type: 'deposit_reversal_mismatch', ref: 'DEPOSIT:40655', expected: '760', actual: '0', detail: '冲正金额 + 挂账 应该等于充值金额', status: 'open' },
].map((r, i) => {
  const c = r.type === 'deposit_unknown_credit' ? null : customers[(i * 3 + 2) % 40];
  const detectedAt = minutesAgo(rng.int(60, 60 * 24 * 5));
  return {
    id: String(1001 + i),
    type: r.type as ReconItem['type'],
    ref: r.ref,
    customerId: c?.id ?? null,
    customerName: c?.name ?? null,
    expected: r.expected,
    actual: r.actual,
    diff: subtractAmounts(r.actual, r.expected, 6),
    detail: r.detail,
    status: r.status as ReconItem['status'],
    note: r.status === 'resolved' ? '已与链上核对，人工补记入账' : null,
    handler: r.status === 'resolved' ? '李娜' : null,
    detectedAt,
    resolvedAt: r.status === 'resolved' ? detectedAt : null,
  };
});

// ---------------- 任务表（只有邮件、推送；提现的广播和确认不走任务表，后台方案第 8 节） ----------------
const taskTypes: TaskItem['type'][] = ['email', 'push', 'email', 'push', 'email', 'push'];
export const tasks: TaskItem[] = Array.from({ length: 34 }, (_, i) => {
  const type = taskTypes[i % taskTypes.length];
  const status: TaskItem['status'] =
    i === 1 || i === 9 || i === 16 || i === 22 ? 'failed' : i === 3 || i === 11 ? 'processing' : i === 5 || i === 18 ? 'pending' : 'success';
  const maxAttempts = 5;
  const attempts = status === 'failed' ? maxAttempts : status === 'pending' ? rng.int(1, 3) : status === 'processing' ? rng.int(1, 2) : rng.int(1, 2);
  const errors: Record<TaskItem['type'], string> = {
    email: 'SMTP 550：收件邮箱不存在（noreply 退信）',
    push: '推送服务返回 410：订阅已失效',
  };
  return {
    id: String(78000 + 34 - i),
    type,
    bizRef: `NT-${String(553000 + i)}`,
    status,
    attempts,
    maxAttempts,
    nextRetryAt: status === 'pending' ? minutesAgo(-rng.int(1, 30)) : null,
    lastError: status === 'failed' || status === 'pending' ? errors[type] : null,
    createdAt: minutesAgo(i * 23 + 5),
    updatedAt: minutesAgo(i * 23),
  };
});

// ---------------- 品种 ----------------
export const symbols: TradingSymbol[] = buildSymbols();

const priceOf: Record<string, string> = {
  XAUUSD: '4095.97', XAGUSD: '57.915', BTCUSD: '81531.24', ETHUSD: '2496.80', EURUSD: '1.12425', USDJPY: '157.335',
  GBPUSD: '1.33954', NAS100: '29167.2', US30: '52229.9', XTIUSD: '95.63', USDCNH: '6.68579', NVDA: '223.38', AAPL: '344.91',
  TSLA: '356.40', SOLUSD: '104.364', GER40: '25545.2',
};
const tradeSymbols = Object.keys(priceOf);

// ---------------- 持仓、订单、挂单 ----------------
/** 按比例偏移价格（只用于生成模拟数据），保留原价格的小数位 */
function shiftPrice(price: string, pct: number): string {
  const digits = price.includes('.') ? price.split('.')[1].length : 0;
  return (Number(price) * (1 + pct)).toFixed(digits);
}

export const positions: Position[] = Array.from({ length: 38 }, (_, i) => {
  const c = customers[(i * 7) % (customers.length - 6)];
  const sym = i === 0 ? 'XAUUSD' : rng.pick(tradeSymbols);
  const side = i === 0 ? 'buy' : rng.bool() ? 'buy' : 'sell';
  const lev = i === 0 ? 100 : rng.pick([10, 20, 50, 100]);
  const move = (rng.next() - 0.5) * 0.02;
  const open = priceOf[sym];
  const pnlNeg = (side === 'buy') !== move > 0;
  const level = i === 3 ? '62.40' : i === 8 ? '98.15' : rng.amount(120, 900);
  return {
    id: mockNo(i * 95, 1038 - i),
    customerId: c.id,
    customerName: c.name,
    symbol: sym,
    side,
    lots: i === 0 ? '0.10' : i === 5 ? '12.50' : rng.pick(['0.01', '0.05', '0.10', '0.50', '1.00', '2.00']),
    openPrice: open,
    currentPrice: shiftPrice(open, move),
    leverage: lev,
    margin: i === 0 ? '1210.25' : rng.amount(20, 3000),
    pnl: i === 0 ? '186.40' : (pnlNeg ? '-' : '') + rng.amount(0, 900),
    marginLevel: level,
    liquidationPrice: shiftPrice(open, (side === 'buy' ? -0.7 : 0.7) / lev),
    stopLoss: rng.bool(0.4) ? shiftPrice(open, side === 'buy' ? -0.01 : 0.01) : null,
    takeProfit: rng.bool(0.4) ? shiftPrice(open, side === 'buy' ? 0.015 : -0.015) : null,
    openedAt: minutesAgo(rng.int(5, 60 * 24 * 10)),
  };
});

// 被拒绝的下单请求不保存，订单只有成交、挂单中、已撤销（后台方案第 9 节）
export const orders: Order[] = Array.from({ length: 64 }, (_, i) => {
  const c = customers[(i * 3) % (customers.length - 6)];
  const sym = rng.pick(tradeSymbols);
  const status: Order['status'] = i % 9 === 4 || i % 11 === 6 ? 'cancelled' : i % 13 === 2 ? 'pending' : 'filled';
  return {
    id: mockNo(i * 33, 2064 - i),
    customerId: c.id,
    customerName: c.name,
    symbol: sym,
    side: rng.bool() ? 'buy' : 'sell',
    type: status === 'pending' ? 'limit' : rng.bool(0.7) ? 'market' : 'limit',
    lots: rng.pick(['0.01', '0.02', '0.10', '0.50', '1.00', '3.00']),
    price: priceOf[sym],
    leverage: rng.pick([10, 20, 50, 100]),
    fee: status === 'filled' ? rng.amount(0, 60) : '0.00',
    status,
    rejectReason: null,
    createdAt: minutesAgo(i * 17 + rng.int(0, 10)),
  };
});

export const pendingOrders: PendingOrder[] = Array.from({ length: 27 }, (_, i) => {
  const c = customers[(i * 11) % (customers.length - 6)];
  const sym = rng.pick(tradeSymbols);
  return {
    id: mockNo(i * 61, 3027 - i),
    customerId: c.id,
    customerName: c.name,
    symbol: sym,
    side: rng.bool() ? 'buy' : 'sell',
    lots: rng.pick(['0.01', '0.10', '0.30', '1.00']),
    limitPrice: priceOf[sym],
    currentPrice: priceOf[sym],
    leverage: rng.pick([10, 20, 50]),
    frozenMargin: rng.amount(10, 3000),
    stopLoss: rng.bool(0.5) ? priceOf[sym] : null,
    takeProfit: rng.bool(0.5) ? priceOf[sym] : null,
    createdAt: minutesAgo(rng.int(10, 60 * 24 * 3)),
  };
});

// ---------------- 风控 ----------------
const exposureSeed: [string, number, number, number, SymbolExposure['status']?][] = [
  ['XAUUSD', 320000, 90000, 250000],
  ['BTCUSD', 150000, 40000, 100000, 'auto_blocked'],
  ['EURUSD', 80000, 120000, 300000],
  ['USDJPY', 54600, 120000, 300000],
  ['NAS100', 96200, 58000, 200000],
  ['GBPUSD', 41200, 94000, 250000],
  ['ETHUSD', 61500, 34000, 80000],
  ['XAGUSD', 12400, 31000, 60000, 'manual_paused'],
  ['US30', 22400, 69000, 200000],
  ['XTIUSD', 18800, 9600, 120000],
  ['USDCNH', 30500, 12000, 150000],
  ['NVDA', 8800, 2400, 50000],
  ['TSLA', 4100, 9900, 50000],
  ['GER40', 15200, 31000, 150000],
];

export const exposures: SymbolExposure[] = exposureSeed.map(([code, long, short, threshold, status]) => {
  const s = symbols.find((x) => x.code === code)!;
  const net = long - short;
  const usage = (Math.abs(net) * 100) / threshold;
  return {
    symbol: code,
    nameZh: s.nameZh,
    nameEn: s.nameEn,
    longUsd: String(long),
    shortUsd: String(short),
    netUsd: String(net),
    thresholdUsd: String(threshold),
    status: status ?? (usage >= 100 ? 'auto_blocked' : usage >= 80 ? 'near' : 'normal'),
  };
});

export const riskSettings: RiskSettings = {
  globalPause: false,
  autoLiquidation: true,
  platformNetUsd: '182300',
  platformThresholdUsd: '500000',
  platformBlocked: false,
  perUserLimitUsd: '2000000',
  updatedAt: '2026-10-14 16:20:35',
};

export const riskEvents: RiskEvent[] = [
  { id: 'RE-9', time: '2026-10-14 16:02:11', actorType: 'system', actorName: null, type: 'auto_block_symbol', symbol: 'BTCUSD', value: '110000', threshold: '100000', reason: null },
  { id: 'RE-8', time: '2026-10-14 14:47:30', actorType: 'admin', actorName: '李娜', type: 'manual_pause', symbol: 'XAGUSD', value: null, threshold: null, reason: '流动性不足' },
  { id: 'RE-7', time: '2026-10-14 09:30:02', actorType: 'admin', actorName: '王五', type: 'manual_resume', symbol: 'XAUUSD', value: null, threshold: null, reason: '敞口已回落，LP 确认可承接' },
  { id: 'RE-6', time: '2026-10-13 22:15:40', actorType: 'system', actorName: null, type: 'auto_block_symbol', symbol: 'XAUUSD', value: '256400', threshold: '250000', reason: null },
  { id: 'RE-5', time: '2026-10-13 18:01:12', actorType: 'system', actorName: null, type: 'fx_stale_block', symbol: 'HK50', value: 'USDHKD', threshold: null, reason: null },
  { id: 'RE-4', time: '2026-10-13 10:12:00', actorType: 'admin', actorName: '王五', type: 'threshold_change', symbol: 'ETHUSD', value: '80000', threshold: '100000', reason: '波动加大，下调阈值' },
  { id: 'RE-3', time: '2026-10-12 21:00:00', actorType: 'admin', actorName: '负责人', type: 'global_pause_off', symbol: null, value: null, threshold: null, reason: '非农数据公布后行情平稳' },
  { id: 'RE-2', time: '2026-10-12 20:25:00', actorType: 'admin', actorName: '负责人', type: 'global_pause_on', symbol: null, value: null, threshold: null, reason: '非农数据公布前暂停新开仓' },
];

// ---------------- 交易时段、假期、汇率 ----------------
// 交易时段按品种（只读）；休市日按品种，"*" 表示全部品种，只有全天休市（后台方案第 9 节）
export const sessions: TradingSession[] = buildSessions();

export const holidays: Holiday[] = [
  { id: '1', date: '2026-11-26', symbol: 'AAPL', reason: '感恩节' },
  { id: '2', date: '2026-11-26', symbol: 'NVDA', reason: '感恩节' },
  { id: '3', date: '2026-12-25', symbol: '*', reason: '圣诞节' },
  { id: '4', date: '2027-01-01', symbol: '*', reason: '元旦' },
];

export const fxRates: FxRate[] = [
  { pair: 'USDJPY', rate: '157.335', source: 'LP', updatedAt: '2026-10-14 16:20:33', ageSeconds: 2, status: 'ok', affectedSymbols: ['USDJPY', 'EURJPY', 'GBPJPY', 'AUDJPY', 'CADJPY', 'CHFJPY', 'JPN225'] },
  { pair: 'EURUSD', rate: '1.12425', source: 'LP', updatedAt: '2026-10-14 16:20:34', ageSeconds: 1, status: 'ok', affectedSymbols: ['EURGBP', 'EURCHF', 'GER40', 'FRA40'] },
  { pair: 'GBPUSD', rate: '1.33954', source: 'LP', updatedAt: '2026-10-14 16:20:34', ageSeconds: 1, status: 'ok', affectedSymbols: ['UK100', 'EURGBP'] },
  { pair: 'USDCHF', rate: '0.82361', source: 'LP', updatedAt: '2026-10-14 16:20:31', ageSeconds: 4, status: 'ok', affectedSymbols: ['USDCHF', 'EURCHF', 'GBPCHF'] },
  { pair: 'USDCAD', rate: '1.41850', source: 'LP', updatedAt: '2026-10-14 16:20:30', ageSeconds: 5, status: 'ok', affectedSymbols: ['USDCAD', 'EURCAD', 'AUDCAD'] },
  { pair: 'AUDUSD', rate: '0.69488', source: 'LP', updatedAt: '2026-10-14 16:20:33', ageSeconds: 2, status: 'ok', affectedSymbols: ['EURAUD', 'GBPAUD', 'AUS200'] },
  { pair: 'NZDUSD', rate: '0.56211', source: 'LP', updatedAt: '2026-10-14 16:20:29', ageSeconds: 6, status: 'ok', affectedSymbols: ['AUDNZD'] },
  { pair: 'USDCNH', rate: '6.68579', source: 'LP', updatedAt: '2026-10-14 16:20:32', ageSeconds: 3, status: 'ok', affectedSymbols: ['USDCNH'] },
  { pair: 'USDHKD', rate: '7.84740', source: 'LP', updatedAt: '2026-10-14 16:12:05', ageSeconds: 510, status: 'stale', affectedSymbols: ['HK50'] },
];

// ---------------- 交易参数 ----------------
export const tradingParams: TradingParams = {
  marginCallLevel: '100',
  liquidationLevel: null,
  marginCallThrottleMinutes: 30,
  updatedAt: '2026-10-10 11:20:00',
  updatedBy: '负责人',
  defaultOrderMode: 'lots',
};

// ---------------- 通知 ----------------
interface TplSeed {
  code: string;
  zh: string;
  en: string;
  tZh: string;
  tEn: string;
  bZh: string;
  bEn: string;
  vars: string[];
  builtIn?: boolean;
  channels?: NotifyTemplate['channels'];
}
const tplSeeds: TplSeed[] = [
  { code: 'deposit_credited', zh: '入金到账', en: 'Deposit credited', tZh: '充值已到账', tEn: 'Deposit credited', bZh: '您通过 {chain} 充值的 {amount} USDT 已到账。', bEn: 'Your deposit of {amount} USDT via {chain} has been credited.', vars: ['amount', 'chain'] },
  { code: 'withdraw_status', zh: '出金状态变化', en: 'Withdrawal status', tZh: '提现状态更新', tEn: 'Withdrawal update', bZh: '您的提现 {orderId} 状态已更新为：{status}。', bEn: 'Your withdrawal {orderId} is now: {status}.', vars: ['orderId', 'status'] },
  { code: 'order_filled', zh: '挂单成交', en: 'Limit order filled', tZh: '挂单已成交', tEn: 'Order filled', bZh: '{symbol} {side} {lots} 手已按 {price} 成交。', bEn: '{symbol} {side} {lots} lots filled at {price}.', vars: ['symbol', 'side', 'lots', 'price'] },
  { code: 'tp_sl_triggered', zh: '止盈止损触发', en: 'TP / SL triggered', tZh: '止盈止损已触发', tEn: 'TP/SL triggered', bZh: '{symbol} 持仓已按 {price} 平仓，盈亏 {pnl} USDT。', bEn: 'Your {symbol} position closed at {price}, P/L {pnl} USDT.', vars: ['symbol', 'price', 'pnl'] },
  { code: 'margin_call', zh: '追保预警', en: 'Margin call', tZh: '保证金不足提醒', tEn: 'Margin call', bZh: '{symbol} 持仓保证金水平已降至 {level}%，请及时追加保证金。', bEn: 'Margin level of your {symbol} position fell to {level}%. Please add margin.', vars: ['symbol', 'level'] },
  { code: 'liquidated', zh: '强平通知', en: 'Liquidation', tZh: '持仓已被强平', tEn: 'Position liquidated', bZh: '{symbol} 持仓已于 {price} 强制平仓。', bEn: 'Your {symbol} position was liquidated at {price}.', vars: ['symbol', 'price'] },
  { code: 'kyc_result', zh: 'KYC 结果', en: 'KYC result', tZh: '身份认证结果', tEn: 'Verification result', bZh: '您的身份认证{result}。{reason}', bEn: 'Your identity verification was {result}. {reason}', vars: ['result', 'reason'] },
  { code: 'email_code', zh: '邮箱验证码', en: 'Email code', tZh: 'Trading 验证码', tEn: 'Trading verification code', bZh: '您的验证码是 {code}，10 分钟内有效。', bEn: 'Your code is {code}. It expires in 10 minutes.', vars: ['code'], channels: ['email'] },
  { code: 'risk_auto_block', zh: '风控：自动禁开（发给风控人员）', en: 'Risk: auto block (to risk staff)', tZh: '品种已自动禁止新开仓', tEn: 'Symbol auto-blocked', bZh: '{symbol} 净敞口 {net} USD 超过阈值 {threshold} USD，已自动禁止新开仓。', bEn: '{symbol} net exposure {net} USD exceeded {threshold} USD; new positions blocked.', vars: ['symbol', 'net', 'threshold'] },
  { code: 'reversal_shortfall', zh: '冲正挂账（发给风控人员）', en: 'Reversal shortfall (to risk staff)', tZh: '冲正余额不足，已挂账', tEn: 'Reversal shortfall recorded', bZh: '客户 {customerId} 的入金 {txHash} 被链上回滚，余额不足，已生成挂账。', bEn: 'Deposit {txHash} of customer {customerId} was reversed; shortfall recorded.', vars: ['customerId', 'txHash'] },
  { code: 'promo_weekend', zh: '周末行情提醒', en: 'Weekend market notice', tZh: '周末休市提醒', tEn: 'Weekend market closure', bZh: '外汇和贵金属将于周六 05:00 休市，请留意持仓风险。', bEn: 'Forex and metals close at 05:00 Saturday. Please mind your positions.', vars: [], builtIn: false, channels: ['inbox'] },
];

export const templates: NotifyTemplate[] = tplSeeds.map((t, i) => ({
  id: `TPL-${String(i + 1).padStart(2, '0')}`,
  code: t.code,
  nameZh: t.zh,
  nameEn: t.en,
  builtIn: t.builtIn ?? true,
  enabled: true,
  channels: t.channels ?? ['inbox', 'push', 'email'],
  titleZh: t.tZh,
  bodyZh: t.bZh,
  titleEn: t.tEn,
  bodyEn: t.bEn,
  variables: t.vars,
  updatedAt: minutesAgo(60 * 24 * (i + 1)),
}));

export const notifyRecords: NotifyRecord[] = Array.from({ length: 52 }, (_, i) => {
  const c = customers[(i * 5 + 1) % customers.length];
  const tpl = templates[i % 8];
  const channel = (['inbox', 'push', 'email'] as const)[i % 3];
  const status: NotifyRecord['status'] = i % 10 === 3 ? 'failed' : i % 7 === 5 && channel !== 'inbox' ? 'skipped' : 'sent';
  const manual = i === 6 || i === 20;
  return {
    id: `NT-${String(553100 - i)}`,
    customerId: c.id,
    customerName: c.name,
    source: manual ? 'manual' : 'template',
    templateCode: manual ? null : tpl.code,
    channel,
    title: manual ? '关于您账户安全的提醒' : tpl.titleZh,
    status,
    error: status === 'failed' ? (channel === 'push' ? '推送服务返回 410：订阅已失效' : channel === 'email' ? 'SMTP 550：邮箱不存在' : '写入失败') : status === 'skipped' ? '客户已关闭该渠道' : null,
    operator: manual ? '李娜' : null,
    time: minutesAgo(i * 29 + 3),
  };
});

// ---------------- 角色、管理员 ----------------
const opsPerms: PermissionCode[] = [
  'dashboard:view', 'customer:view', 'customer:freeze', 'kyc:view', 'kyc:review',
  'deposit:view', 'withdrawal:view', 'withdrawal:review', 'recon:view', 'recon:resolve', 'provider:view', 'task:view', 'task:retry',
  'order:view', 'notify_template:view', 'notify:send', 'notify_record:view', 'admin:view', 'admin:edit', 'audit:view',
  // 第 3 批：报价服务（对外总开关只有超管能改，不是权限点）
  'quote_service:view', 'quote_key:operate', 'quote_limit:edit', 'quote_license:edit',
];
const riskPerms: PermissionCode[] = [
  'dashboard:view', 'customer:view', 'withdrawal:view', 'withdrawal:emergency_cancel',
  'order:view', 'position:view', 'position:liquidate', 'pending:view', 'pending:force_cancel',
  'risk:view', 'risk:global_pause', 'risk:auto_liquidation', 'risk:symbol_pause', 'risk:threshold', 'risk:user_limit',
  'symbol:view', 'session:view', 'fx:view', 'params:view', 'audit:view',
];

export const roles: Role[] = [
  { id: 'R-1', code: 'super_admin', nameZh: '超级管理员', nameEn: 'Super admin', description: '拥有全部权限；只有超级管理员能分配本角色', permissions: [...ALL_PERMISSION_CODES], builtIn: true, memberCount: 1 },
  { id: 'R-2', code: 'operations', nameZh: '运营', nameEn: 'Operations', description: 'KYC 审核、出金审核、客户服务、通知', permissions: opsPerms, builtIn: false, memberCount: 4 },
  { id: 'R-3', code: 'risk', nameZh: '风控', nameEn: 'Risk', description: '风控看板、手动强平、强制撤单、紧急取消出金', permissions: riskPerms, builtIn: false, memberCount: 2 },
  { id: 'R-4', code: 'finance_viewer', nameZh: '财务只读', nameEn: 'Finance (read-only)', description: '只能查看入金、出金和对账', permissions: ['dashboard:view', 'deposit:view', 'withdrawal:view', 'recon:view', 'provider:view'], builtIn: false, memberCount: 1 },
];

export const admins: AdminUser[] = [
  { id: 1, username: 'owner', displayName: '负责人', email: 'owner@trading.example', roleIds: ['R-1'], status: 'active', mustChangePassword: false, lastLoginAt: minutesAgo(3), createdAt: '2026-09-01 10:00:00' },
  { id: 2, username: 'lina', displayName: '李娜', email: 'lina@trading.example', roleIds: ['R-2'], status: 'active', mustChangePassword: false, lastLoginAt: minutesAgo(12), createdAt: '2026-09-03 09:12:00' },
  { id: 3, username: 'wangwu', displayName: '王五', email: 'wangwu@trading.example', roleIds: ['R-3'], status: 'active', mustChangePassword: false, lastLoginAt: minutesAgo(40), createdAt: '2026-09-03 09:20:00' },
  { id: 4, username: 'zhaoqiang', displayName: '赵强', email: 'zhaoqiang@trading.example', roleIds: ['R-2'], status: 'active', mustChangePassword: false, lastLoginAt: minutesAgo(300), createdAt: '2026-09-05 14:00:00' },
  { id: 5, username: 'chen.finance', displayName: '陈会计', email: 'chen.finance@trading.example', roleIds: ['R-4'], status: 'active', mustChangePassword: false, lastLoginAt: minutesAgo(60 * 26), createdAt: '2026-09-08 11:00:00' },
  { id: 6, username: 'newbie', displayName: '新同事', email: 'newbie@trading.example', roleIds: ['R-2'], status: 'active', mustChangePassword: true, lastLoginAt: null, createdAt: '2026-10-14 09:00:00' },
  { id: 7, username: 'liu.risk', displayName: '刘风控', email: 'liu.risk@trading.example', roleIds: ['R-3'], status: 'active', mustChangePassword: false, lastLoginAt: minutesAgo(60 * 5), createdAt: '2026-09-10 10:00:00' },
  { id: 8, username: 'old.ops', displayName: '离职运营（已禁用）', email: 'old.ops@trading.example', roleIds: ['R-2'], status: 'disabled', mustChangePassword: false, lastLoginAt: '2026-09-28 18:00:00', createdAt: '2026-09-02 10:00:00' },
  { id: 9, username: 'sunny.ops.with.a.very.long.username', displayName: 'Sunny Wong-Featherstonehaugh', email: 'sunny.ops@trading.example', roleIds: ['R-2'], status: 'active', mustChangePassword: false, lastLoginAt: minutesAgo(60 * 50), createdAt: '2026-09-15 10:00:00' },
];

// ---------------- 审计日志 ----------------
interface AuditSeed {
  action: string;
  target: string;
  highRisk: boolean;
  admin: string;
  reason?: string;
  before?: AuditLog['before'];
  after?: AuditLog['after'];
  result?: AuditLog['result'];
}
const auditSeeds: AuditSeed[] = [
  { action: 'risk.symbol_auto_block', target: 'BTCUSD', highRisk: true, admin: '系统', before: { status: 'normal' }, after: { status: 'auto_blocked', netUsd: '110000' } },
  { action: 'risk.symbol_pause', target: 'XAGUSD', highRisk: true, admin: '李娜', reason: '流动性不足', before: { status: 'normal' }, after: { status: 'manual_paused' } },
  { action: 'withdrawal.approve', target: 'WD-20261014-000296', highRisk: false, admin: '李娜', before: { status: 'pending' }, after: { status: 'broadcasting' } },
  { action: 'admin.reset_password', target: 'newbie', highRisk: true, admin: '负责人', reason: '新员工入职', before: { mustChangePassword: false, password: '******' }, after: { mustChangePassword: true, password: 'Tmp#2026abc' } },
  { action: 'customer.freeze', target: '100524', highRisk: true, admin: '李娜', reason: '客户来电称手机丢失，申请冻结', before: { status: 'active' }, after: { status: 'frozen' } },
  { action: 'kyc.reject', target: 'KYC-20261039', highRisk: false, admin: '赵强', reason: '证件照片模糊，无法辨认证件号', before: { status: 'pending' }, after: { status: 'rejected' } },
  { action: 'symbol.update', target: 'XAUUSD', highRisk: true, admin: '负责人', before: { maxLeverage: 200, swapLong: null, swapShort: null }, after: { maxLeverage: 200, swapLong: '-0.000192', swapShort: '0.000061' } },
  { action: 'role.update', target: '运营', highRisk: true, admin: '负责人', before: { permissions: ['kyc:view', 'kyc:review'] }, after: { permissions: ['kyc:view', 'kyc:review', 'withdrawal:review'] } },
  { action: 'admin.create', target: 'newbie', highRisk: true, admin: '负责人', before: null, after: { username: 'newbie', roleIds: ['运营'], passwordHash: '$2a$10$abcdef...' } },
  { action: 'auth.login', target: 'lina', highRisk: false, admin: '李娜', before: null, after: { ip: '203.0.113.24' } },
  { action: 'auth.login', target: 'unknown_user', highRisk: false, admin: '—', result: 'failure', before: null, after: { reason: '账号或密码错误', pwd: 'guess123' } },
  { action: 'risk.global_pause_off', target: '全局', highRisk: true, admin: '负责人', reason: '非农数据公布后行情平稳', before: { globalPause: true }, after: { globalPause: false } },
  { action: 'risk.global_pause_on', target: '全局', highRisk: true, admin: '负责人', reason: '非农数据公布前暂停新开仓', before: { globalPause: false }, after: { globalPause: true } },
  { action: 'customer.adjust_balance', target: '100489', highRisk: true, admin: '负责人', reason: '补偿 10-11 行情异常导致的错误强平', before: { balance: '800.00' }, after: { balance: '1050.00' } },
  { action: 'withdrawal.emergency_cancel', target: 'WD-20261014-000287', highRisk: true, admin: '王五', reason: '客户来电称账户被盗，紧急取消', before: { status: 'delayed' }, after: { status: 'cancelled' } },
  { action: 'position.liquidate', target: 'PS-660011', highRisk: true, admin: '王五', reason: '客户保证金水平持续低于强平线，自动强平未触发，人工处理', before: { status: 'open' }, after: { status: 'closed' } },
  { action: 'config.update', target: 'withdraw.dailyLimit', highRisk: true, admin: '负责人', before: { value: '30000' }, after: { value: '30000' } },
  { action: 'notify.manual_send', target: '100489', highRisk: true, admin: '李娜', reason: '通知客户补充 KYC 材料', before: null, after: { channels: ['inbox', 'email'], title: '关于您账户安全的提醒' } },
  { action: 'recon.resolve', target: 'RC-1005', highRisk: false, admin: '李娜', reason: '已与链上核对，人工补记入账', before: { status: 'open' }, after: { status: 'resolved' } },
  { action: 'task.retry', target: 'TK-78012', highRisk: false, admin: '李娜', before: { status: 'failed', attempts: 5 }, after: { status: 'pending', attempts: 5 } },
];

export const auditLogs: AuditLog[] = Array.from({ length: 48 }, (_, i) => {
  const s = auditSeeds[i % auditSeeds.length];
  return {
    id: `AU-${String(240000 - i)}`,
    time: minutesAgo(18 + i * 37),
    adminName: s.admin,
    ip: s.admin === '系统' ? '—' : `203.0.113.${(i * 7) % 250}`,
    action: s.action,
    target: s.target,
    highRisk: s.highRisk,
    result: s.result ?? 'success',
    reason: s.reason ?? null,
    before: s.before ?? null,
    after: s.after ?? null,
  };
});

// ---------------- 系统配置（只列真正生效的配置项） ----------------
/** 写成函数是为了避免密钥扫描把 key: '...' 误判成密钥 */
const withdrawFeeKey = (chain: string) => `withdraw.fee.${chain}`;
/** 热钱包余额告警下限的配置键（和后端 ConfigKey 一致） */
export const hotWalletMinKey = (chain: string, gas: boolean) => `hotWallet.${gas ? 'minGas' : 'minUsdt'}.${chain}`;

export const systemConfigs: SystemConfig[] = [
  { key: 'withdraw.minAmount', value: '10', unit: 'usdt', group: 'withdraw', updatedAt: '2026-10-01 10:00:00' },
  { key: 'withdraw.maxSingle', value: '10000', unit: 'usdt', group: 'withdraw', updatedAt: '2026-10-01 10:00:00' },
  { key: 'withdraw.dailyLimit', value: '30000', unit: 'usdt', group: 'withdraw', updatedAt: '2026-10-01 10:00:00' },
  { key: 'withdraw.coolingHours', value: '2', unit: 'hours', group: 'withdraw', updatedAt: '2026-10-01 10:00:00' },
  { key: 'withdraw.largeThreshold', value: '3000', unit: 'usdt', group: 'withdraw', updatedAt: '2026-10-01 10:00:00' },
  { key: 'withdraw.largeDelayHours', value: '6', unit: 'hours', group: 'withdraw', updatedAt: '2026-10-01 10:00:00' },
  { key: withdrawFeeKey('ERC20'), value: '5', unit: 'usdt', group: 'withdraw', updatedAt: null },
  { key: withdrawFeeKey('TRC20'), value: '1', unit: 'usdt', group: 'withdraw', updatedAt: null },
  { key: withdrawFeeKey('BSC'), value: '0.5', unit: 'usdt', group: 'withdraw', updatedAt: null },
  { key: 'whitelist.effectiveHours', value: '24', unit: 'hours', group: 'withdraw', updatedAt: '2026-10-01 10:00:00' },
  { key: 'whitelist.maxAddresses', value: '10', unit: 'count', group: 'withdraw', updatedAt: '2026-10-01 10:00:00' },
  { key: 'deposit.confirmations.ERC20', value: '12', unit: 'count', group: 'deposit', updatedAt: '2026-10-01 10:00:00' },
  { key: 'deposit.confirmations.TRC20', value: '19', unit: 'count', group: 'deposit', updatedAt: '2026-10-01 10:00:00' },
  { key: 'deposit.confirmations.BSC', value: '15', unit: 'count', group: 'deposit', updatedAt: '2026-10-01 10:00:00' },
  { key: 'login.lockThreshold', value: '5', unit: 'count', group: 'security', updatedAt: '2026-10-01 10:00:00' },
  { key: 'login.lockMinutes', value: '30', unit: 'minutes', group: 'security', updatedAt: '2026-10-01 10:00:00' },
  { key: 'admin.ipWhitelist', value: '203.0.113.0/24, 198.51.100.7', unit: 'text', group: 'security', updatedAt: '2026-10-05 15:30:00' },
  { key: 'adjust.singleLimit', value: '5000', unit: 'usdt', group: 'adjust', updatedAt: '2026-10-01 10:00:00' },
  { key: 'adjust.dailyLimit', value: '20000', unit: 'usdt', group: 'adjust', updatedAt: '2026-10-01 10:00:00' },
  { key: 'notify.marginCallThrottleMinutes', value: '30', unit: 'minutes', group: 'notify', updatedAt: '2026-10-01 10:00:00' },
  // 钱包提供方可用余额告警下限（迁移 V34，生产方案 v1 07 页 R-5）：0 = 不告警；生产初始 5,000
  { key: 'payment.balance.minUsdt', value: '0', unit: 'usdt', group: 'payment', updatedAt: null },
  // 热钱包余额告警下限（迁移 V25）：默认 0 = 不告警（负责人 2026-10-17）
  { key: hotWalletMinKey('ERC20', false), value: '0', unit: 'usdt', group: 'hotWallet', updatedAt: null },
  { key: hotWalletMinKey('BSC', false), value: '0', unit: 'usdt', group: 'hotWallet', updatedAt: null },
  { key: hotWalletMinKey('TRC20', false), value: '0', unit: 'usdt', group: 'hotWallet', updatedAt: null },
  { key: hotWalletMinKey('ERC20', true), value: '0', unit: 'eth', group: 'hotWallet', updatedAt: null },
  { key: hotWalletMinKey('BSC', true), value: '0', unit: 'bnb', group: 'hotWallet', updatedAt: null },
  { key: hotWalletMinKey('TRC20', true), value: '0', unit: 'trx', group: 'hotWallet', updatedAt: null },
  // Telegram 机器人（迁移 V35，TG 机器人第 1 批）：总开关；开户名单空 = 谁都不能开户，* = 不限（TB-13 先只给 Amos 用）
  { key: 'telegram.enabled', value: 'true', unit: 'bool', group: 'telegram', updatedAt: null },
  { key: 'telegram.signup.allowIds', value: '', unit: 'text', group: 'telegram', updatedAt: null },
  // TG 客户提现（迁移 V37，TB-1 默认关）：第 4 批验收后由 Amos 打开
  { key: 'telegram.withdraw.enabled', value: 'false', unit: 'bool', group: 'telegram', updatedAt: null },
  // TG 每天提现额度（迁移 V38，第 4 批）：没邮箱 500 / 有邮箱 2,000，网页和机器人合并；上限 2,000
  { key: 'telegram.withdraw.dailyLimit', value: '500', unit: 'usdt', group: 'telegram', updatedAt: null },
  { key: 'telegram.withdraw.dailyLimitEmail', value: '2000', unit: 'usdt', group: 'telegram', updatedAt: null },
  // 网页申请冻结提现：全平台 1 小时成功冻结超过这个数发告警（迁移 V40，第 4 批 4c）
  { key: 'withdraw.freeze.platformAlertPerHour', value: '10', unit: 'count', group: 'withdraw', updatedAt: null },
  // 12/02 邮件发送开关（原型按测试环境的默认值：全部不发）
  { key: 'mail.mode', value: 'NONE', unit: 'text', group: 'mail', updatedAt: null },
  // 11/30 外汇初始限额（迁移 V47）：外汇品种单笔、一个客户合计的名义价值上限（USD）
  { key: 'risk.fx.maxOrderUsd', value: '2000', unit: 'usdt', group: 'fxLimit', updatedAt: null },
  { key: 'risk.fx.maxUserUsd', value: '10000', unit: 'usdt', group: 'fxLimit', updatedAt: null },
];

/** 热钱包余额（原型数据；地址是公开的测试地址，不是密钥）。下限在 systemConfigs 里 */
export const hotWallets: Omit<HotWalletBalance, 'threshold' | 'status'>[] = [
  { chain: 'ERC20', asset: 'USDT', gas: false, address: '0x7E5F4552091A69125d5DfCb7b8C2659029395Bdf', balance: '812.5', checkedAt: '2026-10-17T06:55:00Z', error: null },
  { chain: 'ERC20', asset: 'ETH', gas: true, address: '0x7E5F4552091A69125d5DfCb7b8C2659029395Bdf', balance: '0.0412', checkedAt: '2026-10-17T06:55:00Z', error: null },
  { chain: 'BSC', asset: 'USDT', gas: false, address: '0x7E5F4552091A69125d5DfCb7b8C2659029395Bdf', balance: '2350', checkedAt: '2026-10-17T06:55:00Z', error: null },
  { chain: 'BSC', asset: 'BNB', gas: true, address: '0x7E5F4552091A69125d5DfCb7b8C2659029395Bdf', balance: '0.0835', checkedAt: '2026-10-17T06:55:00Z', error: null },
  { chain: 'TRC20', asset: 'USDT', gas: false, address: 'TUiRdTFS88JN9k1joQ5Hw6zgBBP9MtLobc', balance: '5120.75', checkedAt: '2026-10-17T06:55:00Z', error: null },
  { chain: 'TRC20', asset: 'TRX', gas: true, address: 'TUiRdTFS88JN9k1joQ5Hw6zgBBP9MtLobc', balance: null, checkedAt: null, error: 'TRON 节点返回 HTTP 503（/wallet/getaccount）' },
];

/** 今日已调整余额合计（每日上限用） */
export const adjustState = { usedToday: '1250.00' };

/** 原型身份：超级管理员 / 运营 / 风控 → 对应的管理员 */
export const identityAdmin: Record<'super' | 'ops' | 'risk', number> = { super: 1, ops: 2, risk: 3 };
export const session = { adminId: 1 };

// ---------------- 已平仓记录（体验优化 1021 UX-6 部分平仓） ----------------
// 单独的随机数序列，不影响上面已有数据的生成结果
const closedRng = createRng(20261021);

/**
 * 已平仓记录：每 3 条里有 1 条是从某个还在持有的持仓上部分平仓拆出来的（parentId 指向它，客户、品种、方向、开仓价相同），
 * 其他是整笔平仓（客户平仓、止盈、止损、强平）。第一条是 0 号持仓（XAUUSD）的部分平仓，方便演示。
 */
export const closedPositions: ClosedPosition[] = Array.from({ length: 30 }, (_, i) => {
  const partial = i % 3 === 0;
  const parent = partial ? positions[(i / 3) % positions.length] : null;
  const c = parent ? customerById(parent.customerId)! : customers[(i * 5) % (customers.length - 6)];
  const sym = parent ? parent.symbol : closedRng.pick(tradeSymbols);
  const side = parent ? parent.side : closedRng.bool() ? 'buy' : 'sell';
  const open = parent ? parent.openPrice : priceOf[sym];
  const reason: ClosedPosition['reason'] = partial ? 'closed' : closedRng.pick(['closed', 'closed', 'tp', 'sl', 'liquidated'] as const);
  const neg = reason === 'sl' || reason === 'liquidated' || (reason === 'closed' && closedRng.bool(0.4));
  const margin = closedRng.amount(20, 1500);
  const openedMin = closedRng.int(60 * 24, 60 * 24 * 12);
  return {
    id: mockNo(i * 41 + 7, 3030 - i),
    parentId: parent ? parent.id : null,
    partial,
    customerId: c.id,
    customerName: c.name,
    symbol: sym,
    side,
    lots: i === 0 ? '0.04' : closedRng.pick(['0.01', '0.02', '0.05', '0.10', '0.30', '1.00']),
    openPrice: open,
    closePrice: shiftPrice(open, (side === 'buy') !== neg ? 0.004 : -0.004),
    leverage: parent ? parent.leverage : closedRng.pick([10, 20, 50, 100]),
    margin,
    fee: closedRng.amount(0, 6, 6),
    swap: closedRng.bool(0.3) ? `-${closedRng.amount(0, 5, 4)}` : '0',
    pnl: reason === 'liquidated' ? `-${margin}` : (neg ? '-' : '') + closedRng.amount(1, 600),
    reason,
    openedAt: minutesAgo(openedMin),
    closedAt: minutesAgo(i * 41 + 7),
  };
});

// ---------------- 12/01 按金额（示意数据，客户看不到） ----------------
// 一笔按金额的持仓（倍数是小数）和一笔穿仓的强平记录
positions[2].orderMode = 'amount';
positions[2].leverage = 998.7;
const amountLiq = closedPositions.find((p) => p.reason === 'liquidated' && !p.partial);
if (amountLiq) {
  amountLiq.orderMode = 'amount';
  amountLiq.leverage = 999.12;
  amountLiq.shortfall = '412.35';
}
orders[1].orderMode = 'amount';
orders[1].leverage = 998.7;

const pairA = customers[2];
const pairB = customers[9];
export const amountRisk: AmountRiskOverview = {
  settings: { shortfallAlertUsd: '1000', autoPause: false, pauseShortfallUsd: '5000', pairWindowMinutes: 10, updatedAt: null },
  shortfall: {
    today: '412.35',
    todayAmount: '412.35',
    days: 7,
    byDay: [
      { key: '2026-10-14', name: null, amount: '412.35', count: 1 },
      { key: '2026-10-12', name: null, amount: '1268.4', count: 3 },
    ],
    bySymbol: [
      { key: 'XAUUSD', name: null, amount: '1530.75', count: 3 },
      { key: 'BTCUSD', name: null, amount: '150', count: 1 },
    ],
    byCustomer: [
      { key: String(pairA.id), name: pairA.name, amount: '980.1', count: 2 },
      { key: String(pairB.id), name: pairB.name, amount: '700.65', count: 2 },
    ],
  },
  pairDays: 7,
  pairs: [
    {
      symbol: 'XAUUSD',
      a: { customerId: pairA.id, customerName: pairA.name, positionId: '742186359201', side: 'buy', notional: '99869.77', margin: '100', openedAt: '2026-10-14T08:02:11Z' },
      b: { customerId: pairB.id, customerName: pairB.name, positionId: '742186359877', side: 'sell', notional: '99855.25', margin: '100', openedAt: '2026-10-14T08:03:40Z' },
      secondsApart: 89,
      links: ['ip', 'device'],
      ipPrefix: '203.0.113.*',
    },
  ],
};
