import React, { useEffect, useState } from 'react';
import { api } from '../api.js';

export default function Connect() {
  const [account, setAccount] = useState(null);

  useEffect(() => {
    api.accounts().then((a) => setAccount(a[0] || null)).catch(() => setAccount(null));
  }, []);

  return (
    <div className="panel">
      <h3>Bank connection</h3>
      <div className="sub">TrueLayer sandbox (Open Banking)</div>

      {account ? (
        <div>
          <p><strong>{account.displayName}</strong> · {account.currency}</p>
          <p className="muted">Status: {account.connectionStatus} · Cadence: {account.cadenceTier}</p>
          <p className="muted">
            Consent expires: {account.consentExpiresAt ? new Date(account.consentExpiresAt).toLocaleDateString() : '—'}
          </p>
          <p className="muted" style={{ marginTop: 20, fontSize: 13 }}>
            This local build runs on seeded fixture data through the full ingestion → Kafka →
            categorization → read-model pipeline, so no live bank connection is required.
          </p>
        </div>
      ) : (
        <div className="empty">No connection found.</div>
      )}
    </div>
  );
}
