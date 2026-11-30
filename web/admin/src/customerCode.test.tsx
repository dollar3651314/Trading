/** 11/30（C128）：后台客户详情同时显示内部 ID 和对外客户号（模拟数据模式） */
import { screen } from '@testing-library/react';
import { Route, Routes } from 'react-router-dom';
import * as db from './mocks/data/db';
import { CustomerDetailPage } from './pages/customers/CustomerDetailPage';
import { renderAs } from './test/render';

describe('后台：对外客户号', () => {
  it('客户详情显示对外客户号（内部 ID 照旧显示）', async () => {
    const c = db.customers[0] as (typeof db.customers)[number] & { customerCode?: string };
    c.customerCode = 'K7M2Q9XA';
    try {
      renderAs(
        <Routes>
          <Route path="/customers/:id" element={<CustomerDetailPage />} />
        </Routes>,
        { path: `/customers/${c.id}` },
      );
      expect(await screen.findByTestId('customer-code')).toHaveTextContent('K7M2Q9XA');
      expect(screen.getByText('对外客户号')).toBeInTheDocument();
    } finally {
      delete c.customerCode;
    }
  });
});
