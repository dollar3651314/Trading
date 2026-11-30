-- 对外客户号（11/30 Amos 生产反馈 + C128：顺序的内部用户 ID 不能出现在客户看得到的地方，会暴露平台用户数）：
-- 8 位、随机、不连续，字母表去掉容易混淆的 0 O 1 I L（23456789ABCDEFGHJKMNPQRSTUVWXYZ，31 个字符）；开户时由应用生成（SecureRandom），这里给已有客户补上。
--
-- 可以重跑（#61 审查）：MySQL 的 DDL 会自动提交，迁移中途失败时前面做过的不会回滚，所以每一步都先看做没做过——
--   ① 列不存在才加（可空：测试和旧代码插入时没有也不报错；应用取客户号时没有会当场补）；
--   ② 只给还没有客户号的行补；
--   ③ 补完查一遍重复，重复的重新抽（31^8 ≈ 8.5 千亿种，已有客户很少，基本不会撞；抽三轮）；
--   ④ 唯一键不存在才加（万一三轮后还有重复，这一步失败，修好后重跑即可，前面几步不会重复出错）。
-- 补号用 RAND()（不是密码学随机数）：只给几个老客户用一次；新客户一律由应用用 SecureRandom 生成。

-- ① 加列（不存在才加）
SET @tr_has_col = (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'account_user' AND COLUMN_NAME = 'customer_code');
SET @tr_sql = IF(@tr_has_col = 0,
  'ALTER TABLE account_user ADD COLUMN customer_code CHAR(8) NULL COMMENT ''对外客户号：8 位随机、不连续（不暴露用户数）'' AFTER id',
  'DO 0');
PREPARE tr_stmt FROM @tr_sql;
EXECUTE tr_stmt;
DEALLOCATE PREPARE tr_stmt;

-- ② 只给没有客户号的补
UPDATE account_user SET customer_code = CONCAT(
  SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1), SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1),
  SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1), SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1),
  SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1), SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1),
  SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1), SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1))
WHERE customer_code IS NULL;

-- ③ 重复的重新抽（三轮）
UPDATE account_user u JOIN (SELECT customer_code AS c FROM account_user WHERE customer_code IS NOT NULL GROUP BY customer_code HAVING COUNT(*) > 1) d
  ON u.customer_code = d.c
SET u.customer_code = CONCAT(
  SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1), SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1),
  SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1), SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1),
  SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1), SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1),
  SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1), SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1));
UPDATE account_user u JOIN (SELECT customer_code AS c FROM account_user WHERE customer_code IS NOT NULL GROUP BY customer_code HAVING COUNT(*) > 1) d
  ON u.customer_code = d.c
SET u.customer_code = CONCAT(
  SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1), SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1),
  SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1), SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1),
  SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1), SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1),
  SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1), SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1));
UPDATE account_user u JOIN (SELECT customer_code AS c FROM account_user WHERE customer_code IS NOT NULL GROUP BY customer_code HAVING COUNT(*) > 1) d
  ON u.customer_code = d.c
SET u.customer_code = CONCAT(
  SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1), SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1),
  SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1), SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1),
  SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1), SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1),
  SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1), SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1));

-- ④ 加唯一键（不存在才加）
SET @tr_has_key = (SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'account_user' AND INDEX_NAME = 'uk_account_user_customer_code');
SET @tr_sql = IF(@tr_has_key = 0, 'ALTER TABLE account_user ADD UNIQUE KEY uk_account_user_customer_code (customer_code)', 'DO 0');
PREPARE tr_stmt FROM @tr_sql;
EXECUTE tr_stmt;
DEALLOCATE PREPARE tr_stmt;

-- 客户看得到的模板：Telegram 关联被客服改了（V40）里的"客户号 #{userId}"改成对外客户号 {customerCode}（REPLACE 重跑也不会变；
-- 如果这份模板在后台被改过、原文里没有"客户号 #{userId}"，REPLACE 会落空——上线后按 PR 里的只读查询核对）
UPDATE notify_template SET
  body_zh = REPLACE(body_zh, '客户号 #{userId}', '客户号 {customerCode}'),
  body_en = REPLACE(body_en, 'customer #{userId}', 'customer {customerCode}'),
  title_zh = REPLACE(title_zh, '#{userId}', '{customerCode}'),
  title_en = REPLACE(title_en, '#{userId}', '{customerCode}'),
  variables = 'customerCode,actionZh,actionEn'
WHERE code = 'TELEGRAM_LINK_CHANGED';
