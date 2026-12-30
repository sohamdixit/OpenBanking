const QUERY_API = 'http://localhost:8080';

export const isLoggedIn = () => sessionStorage.getItem('token') !== null;

export function logOut() {
  sessionStorage.removeItem('token');
  window.location.reload();
}

export async function logIn(customer) {
  const res = await fetch(`${QUERY_API}/demo/login`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ customer }),
  });
  if (!res.ok) throw new Error(`login -> ${res.status}`);
  sessionStorage.setItem('token', (await res.json()).token);
}

async function request(path, options = {}) {
  const res = await fetch(QUERY_API + path, {
    ...options,
    headers: { ...options.headers, Authorization: `Bearer ${sessionStorage.getItem('token')}` },
  });
  if (res.status === 401) logOut(); // the token has expired
  if (!res.ok) throw new Error(`${path} -> ${res.status}`);
  return res;
}

const get = async (path) => (await request(path)).json();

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
  recategorize: (id, category) =>
    request(`/api/transactions/${id}/category`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ category }),
    }),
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
