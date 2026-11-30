/** 11/30（C128）：「我的」页显示对外客户号，不显示内部 userId（原来的 "UID U10086"） */
import { screen } from '@testing-library/react';
import { Route, Routes } from 'react-router-dom';
import { renderPage } from '../../test/renderApp';
import Me from './Me';

afterEach(() => localStorage.clear());

describe('「我的」页的客户号', () => {
  it('显示 8 位对外客户号，页面上没有内部 userId', async () => {
    localStorage.setItem('fx.session', JSON.stringify({ token: 't', customerCode: 'K7M2Q9XA', email: 'demo@example.com' }));
    renderPage(
      <Routes>
        <Route path="/me" element={<Me />} />
      </Routes>,
      '/me',
    );
    expect(await screen.findByTestId('me-customer-code')).toHaveTextContent(/^K7M2Q9XA$/);
    expect(screen.getByText('客户号', { exact: false })).toBeInTheDocument();
    expect(document.body.textContent).not.toContain('U10086');
    expect(document.body.textContent).not.toContain('UID');
  });
});
