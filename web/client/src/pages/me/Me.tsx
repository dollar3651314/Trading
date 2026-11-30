/** 我的：资料、身份认证、通知、安全、语言、主题、涨跌颜色、退出登录。 */
import { useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router-dom';
import { getKyc, getProfile } from '../../api/user';
import { useAuth, useTheme } from '../../app/contexts';
import { ErrorState, Loading } from '../../components/AsyncView';
import { Segmented } from '../../components/Form';
import { Icon, type IconName } from '../../components/Icon';
import { PageHeader } from '../../components/Layout';
import { ConfirmDialog } from '../../components/Modal';
import { LangSelect } from '../../components/LangSelect';
import { currentLang } from '../../i18n';
import { useAsync } from '../../hooks/useAsync';
import { openOnboarding } from '../../hooks/useOnboarding';
import { useUnread } from '../../hooks/useUnread';
import { displayName } from '../../lib/profile';

function MenuItem({ to, icon, label, extra }: { to: string; icon: IconName; label: string; extra?: ReactNode }) {
  return (
    <li>
      <Link to={to} className="menu-item">
        <Icon name={icon} size={20} />
        <span className="menu-label">{label}</span>
        {extra}
        <Icon name="chevronRight" size={16} className="chev" />
      </Link>
    </li>
  );
}

export default function Me() {
  const { t, i18n } = useTranslation();
  const navigate = useNavigate();
  const { logout } = useAuth();
  const { theme, setTheme, upDown, setUpDown } = useTheme();
  const unread = useUnread();
  const profile = useAsync(getProfile, 'profile');
  const kyc = useAsync(() => getKyc(currentLang()), `kyc|${i18n.language}`);
  const [confirmOut, setConfirmOut] = useState(false);

  return (
    <div className="page page-me">
      <PageHeader title={t('nav.me')} />
      <section className="card me-card">
        {profile.error && !profile.data ? (
          <ErrorState error={profile.error} onRetry={profile.reload} compact />
        ) : !profile.data ? (
          <Loading rows={2} />
        ) : (
          <>
            <div className="me-avatar" aria-hidden="true">
              {(profile.data.lastName || profile.data.firstName || 'T').slice(0, 1).toUpperCase()}
            </div>
            <div className="me-info">
              <b>{displayName(profile.data, i18n.language)}</b>
              <span className="break">{profile.data.email ?? t('profile.noEmail')}</span>
              <small>
                {t('me.customerCode')} <span className="num" data-testid="me-customer-code">{profile.data.customerCode}</span>
              </small>
            </div>
            {kyc.data && <span className={`kyc-tag k-${kyc.data.status}`}>{t(`kyc.status.${kyc.data.status}`)}</span>}
          </>
        )}
      </section>

      <section className="card flush">
        <h2 className="menu-title">{t('me.account')}</h2>
        <ul className="menu">
          <MenuItem to="/me/profile" icon="user" label={t('me.profile')} />
          <MenuItem to="/me/kyc" icon="shield" label={t('me.kyc')} extra={kyc.data && <span className={`kyc-tag k-${kyc.data.status}`}>{t(`kyc.status.${kyc.data.status}`)}</span>} />
          <MenuItem to="/me/notifications" icon="bell" label={t('me.notifications')} extra={unread > 0 ? <span className="count-badge">{unread}</span> : undefined} />
          <MenuItem to="/me/notify-prefs" icon="bell" label={t('me.notifyPrefs')} />
          <MenuItem to="/me/password" icon="lock" label={t('me.changePassword')} />
          <MenuItem to="/me/withdraw-pin" icon="lock" label={t('me.withdrawPin')} />
          <MenuItem to="/me/recovery" icon="shield" label={t('me.recoveries')} />
          <MenuItem to="/me/withdraw-freeze" icon="lock" label={t('me.withdrawFreeze')} />
          <li>
            <button type="button" className="menu-item" onClick={openOnboarding}>
              <Icon name="checkCircle" size={20} />
              <span className="menu-label">{t('me.onboarding')}</span>
              <Icon name="chevronRight" size={16} className="chev" />
            </button>
          </li>
        </ul>
      </section>

      <section className="card">
        <h2 className="menu-title">{t('me.settings')}</h2>
        <div className="setting-row">
          <span>
            <Icon name="globe" size={20} />
            {t('me.language')}
          </span>
          <LangSelect />
        </div>
        <div className="setting-row">
          <span>
            <Icon name="moon" size={20} />
            {t('me.theme')}
          </span>
          <Segmented
            label={t('me.theme')}
            value={theme}
            onChange={setTheme}
            options={[
              { value: 'light', label: t('me.themeLight') },
              { value: 'dark', label: t('me.themeDark') },
            ]}
          />
        </div>
        <div className="setting-row">
          <span>
            <Icon name="markets" size={20} />
            {t('me.upDown')}
          </span>
          <Segmented
            label={t('me.upDown')}
            value={upDown}
            onChange={setUpDown}
            options={[
              { value: 'green', label: t('me.upDownGreen') },
              { value: 'red', label: t('me.upDownRed') },
            ]}
          />
        </div>
      </section>

      <button type="button" className="btn btn-danger-outline btn-lg btn-block logout" onClick={() => setConfirmOut(true)}>
        <Icon name="logout" size={18} />
        {t('me.logout')}
      </button>
      <p className="footnote">{t('me.version')}</p>
      <ConfirmDialog
        open={confirmOut}
        title={t('me.logoutTitle')}
        confirmText={t('me.logout')}
        tone="danger"
        onClose={() => setConfirmOut(false)}
        onConfirm={async () => {
          await logout();
          navigate('/login', { replace: true });
        }}
      >
        <p>{t('me.logoutBody')}</p>
      </ConfirmDialog>
    </div>
  );
}
