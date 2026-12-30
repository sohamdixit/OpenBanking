import React, { useEffect, useState } from 'react';
import { api } from '../api.js';

function lastSynced(ts) {
  if (!ts) return 'never';
  const diff = Date.now() - new Date(ts).getTime();
  const mins = Math.floor(diff / 60000);
  if (mins < 1) return 'just now';
  if (mins < 60) return `${mins} min ago`;
  const hrs = Math.floor(mins / 60);
  if (hrs < 24) return `${hrs} hr ago`;
  return `${Math.floor(hrs / 24)} d ago`;
}

export default function Header({ tab, setTab }) {
  const [account, setAccount] = useState(null);
  const [syncing, setSyncing] = useState(false);

  async function load() {
    try {
      const accounts = await api.accounts();
      setAccount(accounts[0] || null);
    } catch {
      setAccount(null);
    }
  }

  useEffect(() => {
    load();
    const id = setInterval(load, 30000);
    return () => clearInterval(id);
  }, []);

  async function doSync() {
    if (!account) return;
    setSyncing(true);
    try {
      await api.sync(account.accountId);
      await load();
    } finally {
      setTimeout(() => setSyncing(false), 1200);
    }
  }

  const consentDays = account?.consentExpiresAt
    ? Math.ceil((new Date(account.consentExpiresAt) - Date.now()) / 86400000)
    : null;

  return (
    <>
      <header className="topbar">
        <div className="brand">Open Banking <span>Spend Tracker</span></div>
        <nav>
          <button className={tab === 'dashboard' ? 'active' : ''} onClick={() => setTab('dashboard')}>Dashboard</button>
          <button className={tab === 'transactions' ? 'active' : ''} onClick={() => setTab('transactions')}>Transactions</button>
          <button className={tab === 'connect' ? 'active' : ''} onClick={() => setTab('connect')}>Connect</button>
        </nav>
        <div className="sync">
          {account ? (
            <>
              <span className={`dot ${syncing ? 'syncing' : ''}`} />
              <span>{syncing ? 'Syncing…' : `Synced ${lastSynced(account.lastSyncedAt)}`}</span>
              <button className="btn" onClick={doSync} disabled={syncing}>Sync now</button>
            </>
          ) : (
            <span>No account</span>
          )}
        </div>
      </header>

      {consentDays !== null && consentDays <= 7 && (
        <div className="banner">
          Bank connection expires in {consentDays} day{consentDays === 1 ? '' : 's'}. Reconnect to keep syncing.
        </div>
      )}
    </>
  );
}
