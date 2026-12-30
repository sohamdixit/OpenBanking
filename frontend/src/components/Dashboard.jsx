import React, { useEffect, useState } from 'react';
import {
  PieChart, Pie, Cell, ResponsiveContainer, Tooltip,
  BarChart, Bar, XAxis, YAxis, CartesianGrid,
} from 'recharts';
import { api, formatMoney, isoDate } from '../api.js';

const COLORS = ['#6c8cff', '#38a169', '#d69e2e', '#e05252', '#9f7aea', '#38b2ac', '#ed8936', '#667eea', '#718096'];

export default function Dashboard() {
  const [days, setDays] = useState(90);
  const [byCategory, setByCategory] = useState([]);
  const [overTime, setOverTime] = useState([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState(false);

  useEffect(() => {
    let active = true;
    setLoading(true);
    setError(false);
    // The API's `to` is exclusive, so ask up to tomorrow to include today.
    const from = isoDate(1 - days);
    const to = isoDate(1);
    const granularity = days <= 31 ? 'day' : 'week';
    Promise.all([
      api.spendByCategory(from, to),
      api.spendOverTime(from, to, granularity),
    ])
      .then(([cat, time]) => {
        if (!active) return;
        setByCategory(cat);
        setOverTime(time);
      })
      .catch(() => active && setError(true))
      .finally(() => active && setLoading(false));
    return () => { active = false; };
  }, [days]);

  const total = byCategory.reduce((s, c) => s + c.totalMinor, 0);
  const pieData = byCategory.map((c) => ({ name: c.category, value: c.totalMinor }));
  const timeData = overTime.map((t) => ({ period: t.period.slice(5), total: t.totalMinor / 100 }));

  return (
    <div>
      <div className="controls">
        <span className="muted">Period:</span>
        <select value={days} onChange={(e) => setDays(Number(e.target.value))}>
          <option value={30}>Last 30 days</option>
          <option value={90}>Last 90 days</option>
        </select>
      </div>

      {loading ? (
        <div className="empty">Loading…</div>
      ) : error ? (
        <div className="panel"><div className="empty">Could not load spending. Is query-api running?</div></div>
      ) : total === 0 ? (
        <div className="panel"><div className="empty">
          No spend yet for this period.
        </div></div>
      ) : (
        <>
          <div className="grid" style={{ marginBottom: 20 }}>
            <div className="panel">
              <h3>Total spend</h3>
              <div className="sub">Settled outgoing, last {days} days</div>
              <div className="stat">{formatMoney(-total)}</div>
            </div>
            <div className="panel">
              <h3>Top category</h3>
              <div className="sub">Where most of it went</div>
              <div className="stat small">
                {byCategory[0]?.category} — {formatMoney(-byCategory[0]?.totalMinor)}
              </div>
            </div>
          </div>

          <div className="grid">
            <div className="panel">
              <h3>Spend by category</h3>
              <div className="sub">Settled transactions only</div>
              <ResponsiveContainer width="100%" height={260}>
                <PieChart>
                  <Pie data={pieData} dataKey="value" nameKey="name" innerRadius={60} outerRadius={100} paddingAngle={2}>
                    {pieData.map((_, i) => <Cell key={i} fill={COLORS[i % COLORS.length]} />)}
                  </Pie>
                  <Tooltip formatter={(v) => formatMoney(-v)} contentStyle={{ background: '#1a2130', border: '1px solid #2b3549', borderRadius: 8 }} />
                </PieChart>
              </ResponsiveContainer>
              <div className="legend">
                {pieData.map((d, i) => (
                  <div className="item" key={d.name}>
                    <span className="swatch" style={{ background: COLORS[i % COLORS.length] }} />
                    <span>{d.name}</span>
                    <span className="muted">{formatMoney(-d.value)}</span>
                  </div>
                ))}
              </div>
            </div>

            <div className="panel">
              <h3>Spend over time</h3>
              <div className="sub">{days <= 31 ? 'Daily' : 'Weekly'} totals</div>
              <ResponsiveContainer width="100%" height={300}>
                <BarChart data={timeData}>
                  <CartesianGrid strokeDasharray="3 3" stroke="#2b3549" />
                  <XAxis dataKey="period" stroke="#8a97ad" fontSize={11} />
                  <YAxis stroke="#8a97ad" fontSize={11} />
                  <Tooltip formatter={(v) => formatMoney(-Math.round(v * 100))} contentStyle={{ background: '#1a2130', border: '1px solid #2b3549', borderRadius: 8 }} labelStyle={{ color: '#e6ebf5' }} />
                  <Bar dataKey="total" fill="#6c8cff" radius={[4, 4, 0, 0]} />
                </BarChart>
              </ResponsiveContainer>
            </div>
          </div>
        </>
      )}
    </div>
  );
}
