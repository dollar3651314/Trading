-- 对外客户号（11/30 Amos 生产反馈 + C128：顺序的内部用户 ID 不能出现在客户看得到的地方，会暴露平台用户数）：
-- 8 位、随机、不连续，字母表去掉容易混淆的 0 O 1 I L（23456789ABCDEFGHJKMNPQRSTUVWXYZ，31 个字符）；开户时生成，这里给已有客户补上。
-- 先加列（可空，测试和旧代码插入时没有也不报错；应用里取客户号时没有会当场补），补完再加唯一键。
-- 补的时候用 RAND()（已有客户很少，31^8 ≈ 8.5 千亿种，撞号的概率可以忽略；万一撞了加唯一键会失败、迁移整体回滚，重跑就行）
ALTER TABLE account_user ADD COLUMN customer_code CHAR(8) NULL COMMENT '对外客户号：8 位随机、不连续（不暴露用户数）' AFTER id;

UPDATE account_user SET customer_code = CONCAT(
  SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1), SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1),
  SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1), SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1),
  SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1), SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1),
  SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1), SUBSTRING('23456789ABCDEFGHJKMNPQRSTUVWXYZ', 1 + FLOOR(RAND() * 31), 1))
WHERE customer_code IS NULL;

ALTER TABLE account_user ADD UNIQUE KEY uk_account_user_customer_code (customer_code);

-- 客户看得到的模板：Telegram 关联被客服改了（V40）里的"客户号 #{userId}"改成对外客户号 {customerCode}
UPDATE notify_template SET
  body_zh = REPLACE(body_zh, '客户号 #{userId}', '客户号 {customerCode}'),
  body_en = REPLACE(body_en, 'customer #{userId}', 'customer {customerCode}'),
  title_zh = REPLACE(title_zh, '#{userId}', '{customerCode}'),
  title_en = REPLACE(title_en, '#{userId}', '{customerCode}'),
  variables = 'customerCode,actionZh,actionEn'
WHERE code = 'TELEGRAM_LINK_CHANGED';
