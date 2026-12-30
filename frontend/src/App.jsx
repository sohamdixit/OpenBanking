import React, { useState } from 'react';
import Header from './components/Header.jsx';
import Dashboard from './components/Dashboard.jsx';
import Transactions from './components/Transactions.jsx';
import Connect from './components/Connect.jsx';

export default function App() {
  const [tab, setTab] = useState('dashboard');

  return (
    <div className="app">
      <Header tab={tab} setTab={setTab} />
      {tab === 'dashboard' && <Dashboard />}
      {tab === 'transactions' && <Transactions />}
      {tab === 'connect' && <Connect />}
    </div>
  );
}
