import React, { useEffect, useState } from 'react';
import axios from 'axios';

/**
 * Shows a real health badge instead of a hard-coded "System Online" label.
 * Polls Nginx's `/health` (which also depends on the shortener being up via
 * the compose network). States: `checking`, `online`, `offline`.
 */
export default function Header() {
  const [health, setHealth] = useState('checking');

  useEffect(() => {
    let cancelled = false;

    const check = async () => {
      try {
        // VITE_API_URL may point at the API host; fall back to the current
        // origin's /health (Nginx). AbortSignal.timeout keeps the poll cheap.
        const base = import.meta.env.VITE_API_URL || '';
        const url = base
          ? `${base.replace(/\/$/, '')}/actuator/health`
          : '/health';
        const res = await axios.get(url, { timeout: 2000 });
        if (cancelled) return;
        const ok = res.status === 200 && (res.data?.status === 'ok' || res.data?.status === 'UP');
        setHealth(ok ? 'online' : 'offline');
      } catch {
        if (!cancelled) setHealth('offline');
      }
    };

    check();
    const interval = setInterval(check, 15000);
    return () => { cancelled = true; clearInterval(interval); };
  }, []);

  const label = health === 'online' ? 'System Online'
             : health === 'offline' ? 'System Offline'
             : 'Checking…';

  return (
    <header className="header">
      <div className="header-brand">
        <div>
          <div className="header-logo">✂️ Snip</div>
          <div className="header-tagline">URL Shortener at Scale</div>
        </div>
      </div>
      <div className={`header-badge header-badge-${health}`}>
        <span className="dot"></span>
        {label}
      </div>
    </header>
  );
}
