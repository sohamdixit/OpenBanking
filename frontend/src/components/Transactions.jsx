import React, { useEffect, useState } from 'react';
import { api, formatMoney } from '../api.js';

export default function Transactions() {
  const [data, setData] = useState({ items: [], hasMore: false });
  const [categories, setCategories] = useState([]);
  const [searchText, setSearchText] = useState('');
  // Everything that defines the current request. Changing it is the only way to load.
  const [query, setQuery] = useState({ page: 0, status: '', search: '' });
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');

  useEffect(() => {
    api.categories().then(setCategories).catch(() => setCategories([]));
  }, []);

  useEffect(() => {
    let active = true;
    setLoading(true);
    setError('');
    const params = { page: query.page, size: 50 };
    if (query.status) params.status = query.status;
    if (query.search) params.search = query.search;
    api.transactions(params)
      .then((d) => active && setData(d))
      .catch(() => {
        if (!active) return;
        setData({ items: [], hasMore: false });
        setError('Could not load transactions. Is query-api running?');
      })
      .finally(() => active && setLoading(false));
    return () => { active = false; };
  }, [query]);

  const applySearch = () => setQuery((q) => ({ ...q, page: 0, search: searchText }));
  const goTo = (page) => setQuery((q) => ({ ...q, page }));

  async function changeCategory(dedupKey, category) {
    setError('');
    try {
      await api.recategorize(dedupKey, category);
    } catch {
      setError('Could not save the category.');
      return;
    }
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
          value={searchText}
          onChange={(e) => setSearchText(e.target.value)}
          onKeyDown={(e) => e.key === 'Enter' && applySearch()}
          style={{ minWidth: 260 }}
        />
        <select value={query.status} onChange={(e) => { const status = e.target.value; setQuery((q) => ({ ...q, page: 0, status })); }}>
          <option value="">All statuses</option>
          <option value="SETTLED">Settled</option>
          <option value="PENDING">Pending</option>
        </select>
        <button className="btn" onClick={applySearch}>Apply</button>
      </div>

      <p className="muted" style={{ fontSize: 13, marginTop: 0 }}>
        Pending transactions are shown but excluded from spend totals, because their amounts can still change.
      </p>

      {error && <div className="banner">{error}</div>}

      {loading ? (
        <div className="empty">Loading…</div>
      ) : data.items.length === 0 ? (
        !error && <div className="empty">No transactions match.</div>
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
        <button className="btn" disabled={query.page === 0} onClick={() => goTo(query.page - 1)}>Prev</button>
        <span className="muted">Page {query.page + 1}</span>
        <button className="btn" disabled={!data.hasMore} onClick={() => goTo(query.page + 1)}>Next</button>
      </div>
    </div>
  );
}
