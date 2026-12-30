const QUERY_API = 'http://localhost:8080';
const INGEST_API = 'http://localhost:8081';

async function get(base, path) {
  const res = await fetch(base + path);
  if (!res.ok) throw new Error(`${path} -> ${res.status}`);
  return res.json();
}

export const api = {
  accounts: () => get(QUERY_API, '/api/accounts'),
  categories: () => get(QUERY_API, '/api/categories'),
  spendByCategory: (from, to) =>
    get(QUERY_API, `/api/analytics/spend-by-category?from=${from}&to=${to}`),
  spendOverTime: (from, to, granularity) =>
    get(QUERY_API, `/api/analytics/spend-over-time?from=${from}&to=${to}&granularity=${granularity}`),
  transactions: (params) => {
    const q = new URLSearchParams(params).toString();
    return get(QUERY_API, `/api/transactions?${q}`);
  },
  recategorize: async (dedupKey, category) => {
    const res = await fetch(
      `${QUERY_API}/api/transactions/${encodeURIComponent(dedupKey)}/category`,
      {
        method: 'PATCH',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ category }),
      }
    );
    if (!res.ok) throw new Error('recategorize failed');
  },
  sync: async (accountId) => {
    const res = await fetch(`${INGEST_API}/accounts/${accountId}/sync`, { method: 'POST' });
    if (!res.ok) throw new Error('sync failed');
  },
};

export function formatMoney(minor, currency = 'GBP') {
  const sign = minor < 0 ? '-' : '';
  const abs = Math.abs(minor) / 100;
  const symbol = currency === 'GBP' ? '£' : currency + ' ';
  return `${sign}${symbol}${abs.toLocaleString('en-GB', {
    minimumFractionDigits: 2,
    maximumFractionDigits: 2,
  })}`;
}

export function isoDate(d) {
  return d.toISOString().slice(0, 10);
}
