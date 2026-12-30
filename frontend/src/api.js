const QUERY_API = 'http://localhost:8080';

async function get(path) {
  const res = await fetch(QUERY_API + path);
  if (!res.ok) throw new Error(`${path} -> ${res.status}`);
  return res.json();
}

export const api = {
  accounts: () => get('/api/accounts'),
  categories: () => get('/api/categories'),
  spendByCategory: (from, to) =>
    get(`/api/analytics/spend-by-category?from=${from}&to=${to}`),
  spendOverTime: (from, to, granularity) =>
    get(`/api/analytics/spend-over-time?from=${from}&to=${to}&granularity=${granularity}`),
  transactions: (params) => {
    const q = new URLSearchParams(params).toString();
    return get(`/api/transactions?${q}`);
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

/** UTC date, offset from today: 0 is today, 1 is tomorrow. */
export function isoDate(offsetDays) {
  return new Date(Date.now() + offsetDays * 86400000).toISOString().slice(0, 10);
}
