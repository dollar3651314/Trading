/**
 * 第一阶段只走 Telegram（TB-33）：后端说 telegramOnly 时，注册、登录、忘记密码页面都换成"请在 Telegram 打开"提示页。
 * 12/01 改成 fail closed：读不到登录方式（后端不通、网络断了）时也显示提示页（带"重试"），<b>不显示邮箱登录表单</b>——
 * 生产上只用 Telegram 身份，邮箱表单出现只会让客户以为能用邮箱登录（后端那边这些接口照样关着）。只有后端明确说 telegramOnly=false 才显示原页面。
 */
import { useEffect, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { getAuthOptions } from '../../api/auth';
import { Loading } from '../../components/AsyncView';
import TgHint from './TgHint';

export function TelegramOnly({ children }: { children: ReactNode }) {
  const { t } = useTranslation();
  const [only, setOnly] = useState<boolean | 'error' | null>(null);
  const [attempt, setAttempt] = useState(0);
  useEffect(() => {
    let alive = true;
    getAuthOptions().then(
      (o) => alive && setOnly(o.telegramOnly !== false),
      () => alive && setOnly('error'),
    );
    return () => {
      alive = false;
    };
  }, [attempt]);
  if (only === null) return <Loading rows={4} />;
  if (only === 'error') {
    return (
      <TgHint
        key={attempt}
        notice={
          <div className="notice error" role="alert" data-testid="tg-options-failed">
            {t('tg.optionsFailed')}{' '}
            <button
              type="button"
              className="btn btn-sm"
              data-testid="tg-options-retry"
              onClick={() => {
                setOnly(null);
                setAttempt((a) => a + 1);
              }}
            >
              {t('common.retry')}
            </button>
          </div>
        }
      />
    );
  }
  return only ? <TgHint /> : <>{children}</>;
}
