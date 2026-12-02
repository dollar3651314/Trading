/**
 * 12/02 邮件发送开关（系统配置页，分组"邮件"，mail.mode）：显示成中文（全部发送 / 只发告警 / 全部不发），改的时候下拉选，高危确认、写审计。
 * 原型按测试环境的默认值（全部不发）。页面跑模拟数据（mock）模式。
 */
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import * as db from './mocks/data/db';
import { renderAs } from './test/render';
import { ConfigPage } from './pages/system/ConfigPage';

describe('邮件发送开关', () => {
  it('显示"全部不发"；改成"只发告警"要原因、写审计', async () => {
    const c = db.systemConfigs.find((x) => x.key === 'mail.mode')!;
    const saved = { ...c };
    try {
      renderAs(<ConfigPage />);
      const row = (await screen.findByText('邮件发送开关')).closest('tr')!;
      expect(row).toHaveTextContent('邮件');
      expect(row).toHaveTextContent('全部不发');
      fireEvent.click(within(row).getByRole('button'));
      const dialog = await screen.findByRole('dialog');
      expect(dialog).toHaveTextContent('只发告警：只发给风控、运维邮箱的告警邮件');
      fireEvent.mouseDown(within(dialog).getByRole('combobox'));
      fireEvent.click(await screen.findByTitle('只发告警'));
      const boxes = within(dialog).getAllByRole('textbox');
      fireEvent.change(boxes[boxes.length - 1], { target: { value: '测试环境省额度' } });
      const checks = within(dialog).getAllByRole('checkbox');
      fireEvent.click(checks[checks.length - 1]);
      fireEvent.click(within(dialog).getByRole('button', { name: '确认执行' }));
      await waitFor(() => expect(c.value).toBe('ALERTS_ONLY'));
      expect(db.auditLogs.some((a) => a.action === 'config.update' && a.reason === '测试环境省额度')).toBe(true);
    } finally {
      Object.assign(c, saved);
    }
  }, 30_000);
});
