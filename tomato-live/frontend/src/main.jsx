import React, { useState, useEffect } from 'react';
import { createRoot } from 'react-dom/client';
import './style.css';

const STEPS = ['PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED'];

function App() {
  const [form, setForm] = useState({ token: '', id: '' });
  const [live, setLive] = useState(null);
  const [data, setData] = useState(null);
  const [error, setError] = useState('');

  useEffect(() => {
    if (!live) return;
    const es = new EventSource(`/api/orders/${live.id}/track?token=${encodeURIComponent(live.token)}`);
    es.addEventListener('update', e => { setError(''); setData(JSON.parse(e.data)); });
    es.onerror = () => setError('Cannot connect. Check the order number and token.');
    return () => es.close();
  }, [live]);

  return (
    <main>
      <h1>Where is my order?</h1>
      {['id', 'token'].map(k => (
        <label key={k}>{k === 'id' ? 'Order number' : 'Customer token'}
          <input value={form[k]} onChange={e => setForm({ ...form, [k]: e.target.value.trim() })} />
        </label>
      ))}
      <button onClick={() => { setData(null); setLive({ ...form }); }}>Track order</button>
      {error && <p role="alert">{error}</p>}
      {data && (
        <>
          <ol>{STEPS.map((s, i) => <li key={s} className={i <= STEPS.indexOf(data.status) ? 'done' : ''}>{s.replace('_', ' ').toLowerCase()}</li>)}</ol>
          {data.status === 'CANCELLED' && <p>This order was cancelled.</p>}
          {data.eta_seconds != null && <p>Arriving in about {Math.ceil(data.eta_seconds / 60)} min</p>}
          {data.rider && <p>Rider at {data.rider.lat.toFixed(5)}, {data.rider.lng.toFixed(5)}</p>}
        </>
      )}
    </main>
  );
}
createRoot(document.getElementById('root')).render(<App />);
