/**
 * 下单方式（12/01 按金额）：按金额的标"按金额"（倍数是小数，例如 998.7x），按手数的显示浅色"按手数"。旧接口没有这个字段 = 按手数。
 */
import { useTranslation } from 'react-i18next';
import type { OrderMode } from '../api/types';
import { Pill } from './Pill';

export function OrderModeTag({ mode }: { mode?: OrderMode | null }) {
  const { t } = useTranslation();
  return mode === 'amount' ? (
    <span data-testid="mode-amount">
      <Pill tone="info">{t('orderMode.amount')}</Pill>
    </span>
  ) : (
    <span className="muted">{t('orderMode.lots')}</span>
  );
}
