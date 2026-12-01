-- 12/01 Amos 定"A+B"：新设备提醒（LOGIN_NEW_DEVICE）静默发送（disable_notification），并记下这条提醒的消息编号；
-- 下次机器人发主菜单时删掉它（deleteMessage），免得把主菜单的按钮顶上去。机器人只能删 48 小时内的消息，删不掉就算了
ALTER TABLE account_telegram
  ADD COLUMN device_notice_msg_id BIGINT NULL COMMENT '最近一条新设备提醒的 Telegram 消息编号（发主菜单时删掉后清空）' AFTER authorized_at;
