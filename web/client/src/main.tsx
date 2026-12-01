import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import './i18n';
import './styles/tokens.css';
import './styles/base.css';
import './styles/layout.css';
import './styles/components.css';
import './styles/pages.css';
import App from './App';
import { setupStaleClientGuard } from './lib/staleClient';

// 12/01：旧版网页保护（旧的 Service Worker、缓存的旧版页面换成新版），见 lib/staleClient.ts
setupStaleClientGuard();

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <App />
  </StrictMode>,
);
