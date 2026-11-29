/**
 * 方案 B 引导页（11/28 Amos 定方案 B；11/29 Amos 反馈：「在浏览器中应该是引导客户如何关闭 tg 的跳出功能，而不是只引导客户打开 tg」）：
 * 门禁（{@link TelegramGate}）判断不在 Telegram 内置浏览器里时只显示这一页。重点是教客户把 Telegram 从"用外部浏览器打开链接"
 * 改成"在 Telegram 里打开"，再回 Telegram 重新点按钮；「回到机器人」按钮是次要的。
 * 结构：标题 → 按识别出的平台列 3 步（菜单名中英文都写，路径集中在 guideSteps.ts）→ 开关示意图 → 最后一步和机器人按钮
 * → 「改了还是跳到浏览器？」→ 另一种手机的步骤（折叠）→ 冻结、找回入口。
 * 显示一次就匿名计一次数（只报平台大类 IOS / ANDROID / OTHER，不报 UA、不带 Cookie）。
 */
import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import { getAuthOptions } from '../../api/auth';
import { reportGuideShown } from '../../api/tgGate';
import { QrCode } from '../../components/QrCode';
import { platformFamily, type PlatformFamily } from '../../lib/telegramInApp';
import { AuthLayout } from '../auth/AuthLayout';
import { APPROXIMATE, GUIDE_STEPS, type GuideStep } from './guideSteps';
import { botStartLink } from './tgLib';

type Phone = Exclude<PlatformFamily, 'OTHER'>;

function Steps({ phone, en, testId }: { phone: Phone; en: boolean; testId: string }) {
  return (
    <ol className="tg-guide-steps" data-testid={testId}>
      {GUIDE_STEPS[phone].map((s: GuideStep, i) => (
        <li key={i}>
          {en ? s.actionEn : s.actionZh} <b className="tg-guide-menu">「{s.menuZh} / {s.menuEn}」</b>
          {en ? s.afterEn : s.afterZh}
        </li>
      ))}
    </ol>
  );
}

/** 开关示意图（纯 CSS，没有外部图片）：「在 Telegram 里打开链接」打开着 */
function ToggleIllustration() {
  const { t } = useTranslation();
  return (
    <div className="tg-guide-toggle" role="img" aria-label={t('tg.guide.toggleAlt')} data-testid="tg-guide-toggle">
      <span className="tg-guide-toggle-label">{t('tg.guide.toggleLabel')}</span>
      <span className="tg-guide-switch" aria-hidden="true">
        <span className="tg-guide-knob" />
      </span>
      <span className="tg-guide-toggle-on">{t('tg.guide.toggleOn')}</span>
    </div>
  );
}

export default function TgGuide() {
  const { t, i18n } = useTranslation();
  const en = i18n.language?.startsWith('en') ?? false;
  const [bot, setBot] = useState<string | null>(null);
  const [platform] = useState<PlatformFamily>(() => platformFamily());
  useEffect(() => {
    let alive = true;
    getAuthOptions().then(
      (o) => alive && setBot(o.botUsername),
      () => undefined,
    );
    return () => {
      alive = false;
    };
  }, []);
  useEffect(() => {
    reportGuideShown(platform);
  }, [platform]);
  const link = botStartLink(bot, 'open');
  const main: Phone | null = platform === 'OTHER' ? null : platform;
  const others: Phone[] = main === 'IOS' ? ['ANDROID'] : main === 'ANDROID' ? ['IOS'] : ['IOS', 'ANDROID'];
  return (
    <AuthLayout title={t('tg.guide.headline')} subtitle={t('tg.guide.subtitle')}>
      <div className="tg-guide" data-testid="tg-guide" data-platform={platform}>
        <p className="muted small">{t('tg.guide.why')}</p>
        {main ? (
          <>
            <Steps phone={main} en={en} testId="tg-guide-steps" />
            <ToggleIllustration />
          </>
        ) : (
          <p className="notice info" data-testid="tg-guide-desktop">
            {t('tg.guide.desktop')}
          </p>
        )}
        {APPROXIMATE && (
          <p className="muted small" data-testid="tg-guide-approx">
            {t('tg.guide.approximate')}
          </p>
        )}
        <div className="tg-guide-final" data-testid="tg-guide-final">
          <p>
            <b>{t('tg.guide.finalStep')}</b>
          </p>
          {link && (
            <a className="btn btn-outline btn-block" href={link} data-testid="tg-open">
              {t('tg.guide.open', { bot })}
            </a>
          )}
          {/* #55 审查：电脑上打开时保留二维码，用手机扫码在 Telegram 里打开机器人 */}
          {link && !main && (
            <div className="tg-qr" data-testid="tg-guide-qr">
              <QrCode value={link} size={152} label={t('tg.qrLabel')} />
              <small className="muted">{t('tg.qrHint')}</small>
            </div>
          )}
        </div>
        <section className="tg-guide-still" data-testid="tg-guide-unsupported">
          <h2>{t('tg.guide.stillTitle')}</h2>
          <p className="muted small">{t('tg.guide.still')}</p>
        </section>
        {others.map((p) => (
          <details key={p} className="tg-guide-other" data-testid={`tg-guide-other-${p}`}>
            <summary>
              {main ? t('tg.guide.otherPhone') : t(p === 'IOS' ? 'tg.guide.ios' : 'tg.guide.android')}
              {main ? `（${t(p === 'IOS' ? 'tg.guide.ios' : 'tg.guide.android')}）` : ''}
            </summary>
            <Steps phone={p} en={en} testId={`tg-guide-steps-${p}`} />
          </details>
        ))}
        <div className="tg-entries" aria-label={t('tg.entriesTitle')}>
          <h2>{t('tg.entriesTitle')}</h2>
          <Link to="/tg/freeze" className="tg-entry" data-testid="tg-freeze">
            <b>{t('tg.freeze')}</b>
            <small className="muted">{t('tg.freezeDesc')}</small>
          </Link>
          <Link to="/tg/recover" className="tg-entry" data-testid="tg-recover">
            <b>{t('tg.recover')}</b>
            <small className="muted">{t('tg.recoverDesc')}</small>
          </Link>
        </div>
      </div>
    </AuthLayout>
  );
}
