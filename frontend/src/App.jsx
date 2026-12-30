import React, { useState } from 'react';
import Header from './components/Header.jsx';
import Dashboard from './components/Dashboard.jsx';
import Transactions from './components/Transactions.jsx';
import Connect from './components/Connect.jsx';
import Login from './components/Login.jsx';
import { isLoggedIn } from './api.js';

export default function App() {
  const [tab, setTab] = useState('dashboard');
  const [loggedIn, setLoggedIn] = useState(isLoggedIn);

  if (!loggedIn) {
    return <div className="app"><Login onLogin={() => setLoggedIn(true)} /></div>;
  }

  return (
    <div className="app">
      <Header tab={tab} setTab={setTab} />
      {tab === 'dashboard' && <Dashboard />}
      {tab === 'transactions' && <Transactions />}
      {tab === 'connect' && <Connect />}
    </div>
  );
}
