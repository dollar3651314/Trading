-- 11/30 Amos 批准（"B"：交易时段支持时区；"二A"：黄金、白银也加每天的休市）：指数、原油、美股改由 biquote 报价，交易时段按当地时间写，自动跟着夏令时走。
--   ① market_symbol 加 session_tz（IANA 时区名，默认 UTC）：market_session 的开收盘分钟、星期几、休市日的日期都按这个时区解释；
--      没写的品种（外汇、贵金属、加密货币）仍是 UTC，时段不变。
--   ② 改这 18 个品种的时段（biquote 11/18～11/30 的 K 线实测，见 PR）：
--      美国时间（America/New_York）：9 个指数里的 7 个和 XTIUSD——周日 18:00 开、周一到周四每天 17:00～18:00 休市、周五 16:00 收；
--        黄金、白银（Amos 11/30 "二A"）：每周开收盘和以前一样（以前 UTC 周日 22:00 开、周五 21:00 收 = 纽约冬令时周日 17:00、周五 16:00，
--        冬天 UTC 和以前完全一样，夏天整体早一小时），另加周一到周四每天 17:00～18:00 休市（biquote 实测：冬天 UTC 22:00～23:00 没有报价）；
--        XBRUSD 每天休市 17:00～20:00；美股周一到周五 09:30～16:00。
--      HK50 按香港时间（Asia/Hong_Kong，没有夏令时）：本地的三段休市 08:45～09:15、12:30～13:00、16:30～17:15 照实写；
--        跟着纽约走的每天休市（纽约 17:00～18:00 = 香港冬天 06:00～07:00、夏天 05:00～06:00）写成 05:00～07:00 两季都覆盖；
--        周一 07:00 开、周六 04:00 收（纽约冬天的开、夏天的收，取更保守的那个）。
--      AUS200 按悉尼时间（Australia/Sydney）：本地休市 16:30～17:10 照实写；跟着纽约的每天休市在悉尼是 07:00～10:00 之间的某一小时
--        （两地夏令时方向相反），写成 07:00～10:00 全年覆盖；周一 10:00 开、周六 06:00 收。代价：每天比实际多关 2 小时左右。
-- 可以重跑：列不存在才加；时段是先删后插（只动这 16 个品种）。失败后重跑之前要先 `flyway repair`（同 V45、V46）。

SET @tr_has_col = (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'market_symbol' AND COLUMN_NAME = 'session_tz');
SET @tr_sql = IF(@tr_has_col = 0,
  'ALTER TABLE market_symbol ADD COLUMN session_tz VARCHAR(40) NOT NULL DEFAULT ''UTC'' COMMENT ''交易时段、休市日按哪个时区解释（IANA 名，例如 America/New_York）'' AFTER category',
  'DO 0');
PREPARE tr_stmt FROM @tr_sql;
EXECUTE tr_stmt;
DEALLOCATE PREPARE tr_stmt;

UPDATE market_symbol SET session_tz = 'America/New_York'
WHERE code IN ('US30', 'US500', 'NAS100', 'GER40', 'UK100', 'FRA40', 'JPN225', 'XTIUSD', 'XBRUSD', 'AAPL', 'MSFT', 'NVDA', 'TSLA', 'AMZN', 'XAUUSD', 'XAGUSD');
UPDATE market_symbol SET session_tz = 'Asia/Hong_Kong' WHERE code = 'HK50';
UPDATE market_symbol SET session_tz = 'Australia/Sydney' WHERE code = 'AUS200';

DELETE FROM market_session WHERE symbol IN ('US30', 'US500', 'NAS100', 'GER40', 'UK100', 'FRA40', 'JPN225', 'XTIUSD', 'XBRUSD', 'HK50', 'AUS200',
  'AAPL', 'MSFT', 'NVDA', 'TSLA', 'AMZN', 'XAUUSD', 'XAGUSD');

-- 黄金、白银（纽约时间）：周日 17:00～24:00；周一到周四 00:00～17:00、18:00～24:00；周五 00:00～16:00
INSERT INTO market_session (symbol, day_of_week, open_minute, close_minute)
SELECT s.code, 7, 1020, 1440 FROM market_symbol s WHERE s.code IN ('XAUUSD', 'XAGUSD')
UNION ALL SELECT s.code, d.d, 0, 1020 FROM market_symbol s JOIN (SELECT 1 AS d UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4) d WHERE s.code IN ('XAUUSD', 'XAGUSD')
UNION ALL SELECT s.code, d.d, 1080, 1440 FROM market_symbol s JOIN (SELECT 1 AS d UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4) d WHERE s.code IN ('XAUUSD', 'XAGUSD')
UNION ALL SELECT s.code, 5, 0, 960 FROM market_symbol s WHERE s.code IN ('XAUUSD', 'XAGUSD');

-- 星期：1 = 周一 … 7 = 周日；分钟：当地时间从 0 点算起，收盘不含
-- 纽约时间的指数和 XTIUSD：周日 18:00～24:00；周一到周四 00:00～17:00、18:00～24:00；周五 00:00～16:00
INSERT INTO market_session (symbol, day_of_week, open_minute, close_minute)
SELECT s.code, 7, 1080, 1440 FROM market_symbol s WHERE s.code IN ('US30', 'US500', 'NAS100', 'GER40', 'UK100', 'FRA40', 'JPN225', 'XTIUSD')
UNION ALL SELECT s.code, d.d, 0, 1020 FROM market_symbol s JOIN (SELECT 1 AS d UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4) d
  WHERE s.code IN ('US30', 'US500', 'NAS100', 'GER40', 'UK100', 'FRA40', 'JPN225', 'XTIUSD')
UNION ALL SELECT s.code, d.d, 1080, 1440 FROM market_symbol s JOIN (SELECT 1 AS d UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4) d
  WHERE s.code IN ('US30', 'US500', 'NAS100', 'GER40', 'UK100', 'FRA40', 'JPN225', 'XTIUSD')
UNION ALL SELECT s.code, 5, 0, 960 FROM market_symbol s WHERE s.code IN ('US30', 'US500', 'NAS100', 'GER40', 'UK100', 'FRA40', 'JPN225', 'XTIUSD');

-- XBRUSD（纽约时间）：周日 18:00～24:00；周一到周四 00:00～17:00、20:00～24:00；周五 00:00～16:00
INSERT INTO market_session (symbol, day_of_week, open_minute, close_minute)
SELECT s.code, 7, 1080, 1440 FROM market_symbol s WHERE s.code = 'XBRUSD'
UNION ALL SELECT s.code, d.d, 0, 1020 FROM market_symbol s JOIN (SELECT 1 AS d UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4) d WHERE s.code = 'XBRUSD'
UNION ALL SELECT s.code, d.d, 1200, 1440 FROM market_symbol s JOIN (SELECT 1 AS d UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4) d WHERE s.code = 'XBRUSD'
UNION ALL SELECT s.code, 5, 0, 960 FROM market_symbol s WHERE s.code = 'XBRUSD';

-- 美股（纽约时间）：周一到周五 09:30～16:00
INSERT INTO market_session (symbol, day_of_week, open_minute, close_minute)
SELECT s.code, d.d, 570, 960 FROM market_symbol s JOIN (SELECT 1 AS d UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5) d
  WHERE s.code IN ('AAPL', 'MSFT', 'NVDA', 'TSLA', 'AMZN');

-- HK50（香港时间）：周一 07:00～08:45、09:15～12:30、13:00～16:30、17:15～24:00；周二到周五再加 00:00～05:00；周六 00:00～04:00
INSERT INTO market_session (symbol, day_of_week, open_minute, close_minute)
SELECT s.code, d.d, r.o, r.c FROM market_symbol s
  JOIN (SELECT 1 AS d UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5) d
  JOIN (SELECT 420 AS o, 525 AS c UNION ALL SELECT 555, 750 UNION ALL SELECT 780, 990 UNION ALL SELECT 1035, 1440) r
  WHERE s.code = 'HK50'
UNION ALL SELECT s.code, d.d, 0, 300 FROM market_symbol s JOIN (SELECT 2 AS d UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5) d WHERE s.code = 'HK50'
UNION ALL SELECT s.code, 6, 0, 240 FROM market_symbol s WHERE s.code = 'HK50';

-- AUS200（悉尼时间）：周一 10:00～16:30、17:10～24:00；周二到周五再加 00:00～07:00；周六 00:00～06:00
INSERT INTO market_session (symbol, day_of_week, open_minute, close_minute)
SELECT s.code, d.d, r.o, r.c FROM market_symbol s
  JOIN (SELECT 1 AS d UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5) d
  JOIN (SELECT 600 AS o, 990 AS c UNION ALL SELECT 1030, 1440) r
  WHERE s.code = 'AUS200'
UNION ALL SELECT s.code, d.d, 0, 420 FROM market_symbol s JOIN (SELECT 2 AS d UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5) d WHERE s.code = 'AUS200'
UNION ALL SELECT s.code, 6, 0, 360 FROM market_symbol s WHERE s.code = 'AUS200';
