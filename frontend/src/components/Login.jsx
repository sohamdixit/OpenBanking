import React, { useState } from 'react';
import { logIn } from '../api.js';

/** Stands in for the bank's login page. */
export default function Login({ onLogin }) {
  const [error, setError] = useState(false);

  async function choose(customer) {
    setError(false);
    try {
      await logIn(customer);
      onLogin();
    } catch {
      setError(true);
    }
  }

  return (
    <div className="panel">
      <h3>Log in</h3>
      <div className="sub">Demo only: pick a sample customer. A bank would use its own login here.</div>
      <div className="controls">
        <button className="btn" onClick={() => choose('alex')}>Continue as Alex</button>
        <button className="btn" onClick={() => choose('sam')}>Continue as Sam</button>
      </div>
      {error && <div className="banner">Could not log in. Is query-api running?</div>}
    </div>
  );
}
