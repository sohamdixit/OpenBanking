import React, { useEffect, useState } from 'react';
import { api, formatMoney } from '../api.js';

export default function Transactions() {
  const [data, setData] = useState({ items: [], hasMore: false, page: 0 });
  const [categories, setCategories] = useState([]);
  const [page, setPage] = useState(0);
  const [status, setStatus] = useState('');
  const [search, setSearch] = useState('');
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    api.categories().then(setCategories).catch(() => setCategories([]));
  }, []);

  function load() {
    setLoading(true);
    const params = { page, size: 50 };
    if (status) params.status = status;
    if (search) params.search = search;
    api.transactions(params)
      .then(setData)
      .finally(() => setLoading(false));
  }

  useEffect(load, [page, status]);

  async function changeCategory(dedupKey, category) {
    await api.recategorize(dedupKey, category);
    setData((d) => ({
      ...d,
      items: d.items.map((it) =>
        it.dedupKey === dedupKey ? { ...it, category, categorySource: 'MANUAL' } : it
      ),
    }));
  }

  return (
    <div className="panel">
      <div className="controls">
        <input
          placeholder="Search description or merchant…"
          value={search}
          onChange={(e) => setSearch(e.target.value)}
          onKeyDown={(e) => e.key === 'Enter' && (setPage(0), load())}
          style={{ minWidth: 260 }}
        />
        <select value={status} onChange={(e) => { setPage(0); setStatus(e.target.value); }}>
          <option value="">All statuses</option>
          <option value="SETTLED">Settled</option>
          <option value="PENDING">Pending</option>
        </select>
        <button className="btn" onClick={() => { setPage(0); load(); }}>Apply</button>
      </div>

      <p className="muted" style={{ fontSize: 13, marginTop: 0 }}>
        Pending transactions are shown but excluded from spend totals, because their amounts can still change.
      </p>

      {loading ? (
        <div className="empty">Loading…</div>
      ) : data.items.length === 0 ? (
        <div className="empty">No transactions match.</div>
      ) : (
        <table>
          <thead>
            <tr>
              <th>Date</th>
              <th>Description</th>
              <th>Category</th>
              <th style={{ textAlign: 'right' }}>Amount</th>
            </tr>
          </thead>
          <tbody>
            {data.items.map((t) => (
              <tr key={t.dedupKey}>
                <td className="muted">{t.bookedAt.slice(0, 10)}</td>
                <td>
                  {t.merchantName || t.description}
                  {t.status === 'PENDING' && <span className="tag pending" style={{ marginLeft: 8 }}>pending</span>}
                  {t.categorySource === 'UNCATEGORIZED' && <span className="tag uncat" style={{ marginLeft: 8 }}>uncategorized</span>}
                </td>
                <td>
                  <select value={t.category} onChange={(e) => changeCategory(t.dedupKey, e.target.value)}>
                    {categories.includes(t.category) ? null : <option value={t.category}>{t.category}</option>}
                    {categories.map((c) => <option key={c} value={c}>{c}</option>)}
                  </select>
                </td>
                <td className={`amount ${t.amountMinor < 0 ? 'out' : 'in'}`}>
                  {formatMoney(t.amountMinor, t.currency)}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}

      <div className="controls" style={{ marginTop: 16, justifyContent: 'flex-end' }}>
        <button className="btn" disabled={page === 0} onClick={() => setPage((p) => Math.max(0, p - 1))}>Prev</button>
        <span className="muted">Page {page + 1}</span>
        <button className="btn" disabled={!data.hasMore} onClick={() => setPage((p) => p + 1)}>Next</button>
      </div>
    </div>
  );
}
