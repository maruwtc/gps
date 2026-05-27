const express = require('express');
const path    = require('path');
const { execFile } = require('child_process');
const http    = require('http');
const https   = require('https');
const { URLSearchParams } = require('url');

const app = express();
app.use(express.json());
app.use(express.static(path.join(__dirname, 'public')));

// ── State ─────────────────────────────────────────────────────────────────────
const state = {
  location:   { lat: 22.3193, lon: 114.1694 },
  simRunning: false,
};

// ── ADB ───────────────────────────────────────────────────────────────────────
function detectAdb() {
  if (process.platform === 'win32') {
    const local = process.env.LOCALAPPDATA || '';
    const candidates = [
      path.join(local, 'Android', 'Sdk', 'platform-tools', 'adb.exe'),
      'C:\\Android\\sdk\\platform-tools\\adb.exe',
      'adb.exe',
    ];
    for (const c of candidates) {
      try { require('fs').accessSync(c); return c; } catch (_) {}
    }
  } else {
    const home = process.env.HOME || '';
    const candidates = [
      path.join(home, 'Android', 'Sdk', 'platform-tools', 'adb'),
      '/usr/local/bin/adb',
    ];
    for (const c of candidates) {
      try { require('fs').accessSync(c); return c; } catch (_) {}
    }
  }
  return 'adb';  // fallback — relies on PATH
}

const ADB = detectAdb();

function runAdb(args, device) {
  return new Promise(resolve => {
    const cmdArgs = device ? ['-s', device, ...args] : [...args];
    execFile(ADB, cmdArgs, { timeout: 15000 }, (err, stdout, stderr) => {
      if (err && (err.code === 'ENOENT' || err.code === 'EACCES')) {
        resolve({ ok: false, out: '', err: 'ADB not found. Install Android platform-tools and add to PATH.' });
      } else if (err && !stdout) {
        resolve({ ok: false, out: '', err: (stderr || err.message).trim() });
      } else {
        resolve({ ok: !err, out: (stdout || '').trim(), err: (stderr || '').trim() });
      }
    });
  });
}

// ── HTTP helpers for talking to the Android app ───────────────────────────────
function httpGet(host, port, path) {
  return new Promise(resolve => {
    const req = http.request({ hostname: host, port, path, method: 'GET' }, res => {
      let data = '';
      res.on('data', c => data += c);
      res.on('end', () => {
        try { resolve({ ok: true, data: JSON.parse(data) }); }
        catch (_) { resolve({ ok: false, data: null, err: 'Bad response' }); }
      });
    });
    req.on('error', e => resolve({ ok: false, data: null, err: e.message }));
    req.setTimeout(3000, () => { req.destroy(); resolve({ ok: false, data: null, err: 'Timeout — is the app running?' }); });
    req.end();
  });
}

function httpPost(host, port, bodyObj) {
  return new Promise(resolve => {
    const body = JSON.stringify(bodyObj);
    const req  = http.request(
      { hostname: host, port, path: '/location', method: 'POST',
        headers: { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(body) } },
      res => {
        let data = '';
        res.on('data', c => data += c);
        res.on('end', () => {
          try {
            const j = JSON.parse(data);
            resolve({ ok: !!j.ok, out: data, err: j.error || '' });
          } catch (_) { resolve({ ok: res.statusCode === 200, out: data, err: '' }); }
        });
      });
    req.on('error', e  => resolve({ ok: false, out: '', err: e.message }));
    req.setTimeout(5000, () => { req.destroy(); resolve({ ok: false, out: '', err: 'Timeout' }); });
    req.write(body);
    req.end();
  });
}

async function sendGps(lat, lon, device, method, deviceIp) {
  const ls = lat.toFixed(7), os = lon.toFixed(7);

  // ── Our own Android app via ADB port-forward ─────────────────────────────
  if (method === 'app' || method === 'app_adb') {
    const fwd = await runAdb(['forward', 'tcp:8888', 'tcp:8888'], device);
    if (!fwd.ok && !fwd.out) return { ...fwd, method_used: 'app_adb (forward failed)' };
    const r = await httpPost('127.0.0.1', 8888, { lat, lon });
    return { ...r, method_used: 'app_adb' };
  }

  // ── Our own Android app via WiFi (direct IP) ──────────────────────────────
  if (method === 'app_wifi') {
    if (!deviceIp) return { ok: false, out: '', err: 'Device IP required for WiFi mode', method_used: 'app_wifi' };
    const r = await httpPost(deviceIp, 8888, { lat, lon });
    return { ...r, method_used: 'app_wifi' };
  }

  // ── Emulator / shell / intent ─────────────────────────────────────────────
  if (method === 'auto' || method === 'emulator') {
    const r = await runAdb(['emu', 'geo', 'fix', os, ls], device);
    if (r.ok || method === 'emulator') return { ...r, method_used: 'emulator' };
  }

  if (method === 'auto' || method === 'shell') {
    const r = await runAdb(['shell', 'geo', 'fix', os, ls], device);
    if (r.ok || method === 'shell') return { ...r, method_used: 'shell' };
  }

  if (method === 'auto' || method === 'intent') {
    const r = await runAdb([
      'shell', 'am', 'broadcast',
      '-a', 'com.gpsmock.SET_LOCATION',
      '--ef', 'lat', ls, '--ef', 'lon', os,
    ], device);
    return { ...r, method_used: 'intent' };
  }

  return { ok: false, out: '', err: 'No method configured', method_used: 'none' };
}

// ── API ───────────────────────────────────────────────────────────────────────
app.get('/api/adb', async (req, res) => {
  const r = await runAdb(['version']);
  res.json({ found: r.ok, path: r.ok ? ADB : '' });
});

app.get('/api/devices', async (req, res) => {
  const r = await runAdb(['devices', '-l']);
  if (!r.ok && !r.out) return res.json({ devices: [], error: r.err });

  const devices = [];
  for (const line of r.out.split('\n')) {
    const parts = line.trim().split(/\s+/);
    if (parts.length >= 2 && parts[1] === 'device') {
      const id = parts[0];
      const nm = await runAdb(['shell', 'getprop', 'ro.product.model'], id);
      devices.push({ id, name: nm.out || id });
    }
  }
  res.json({ devices });
});

app.get('/api/location', (req, res) => res.json(state.location));

app.post('/api/location', async (req, res) => {
  const { lat, lon, device_id, method = 'auto', device_ip } = req.body;
  state.location = { lat: parseFloat(lat), lon: parseFloat(lon) };
  const r = await sendGps(state.location.lat, state.location.lon,
                          device_id || null, method, device_ip || null);
  res.json(r);
});

// ── Simulation ────────────────────────────────────────────────────────────────
function haversine(a, b) {
  const R = 6371000;
  const f1 = a.lat * Math.PI / 180, f2 = b.lat * Math.PI / 180;
  const df = (b.lat - a.lat) * Math.PI / 180;
  const dl = (b.lng - a.lng) * Math.PI / 180;
  const x = Math.sin(df/2)**2 + Math.cos(f1)*Math.cos(f2)*Math.sin(dl/2)**2;
  return 2 * R * Math.asin(Math.sqrt(x));
}

async function runSim(waypoints, speedKmh, device, method, deviceIp) {
  const speedMs = speedKmh * 1000 / 3600;
  const interval = 1000;
  const dps = speedMs * (interval / 1000);

  for (let i = 0; i < waypoints.length - 1 && state.simRunning; i++) {
    const p1 = waypoints[i], p2 = waypoints[i + 1];
    const dist = haversine(p1, p2);
    const steps = Math.max(1, Math.floor(dist / dps));

    for (let s = 0; s <= steps && state.simRunning; s++) {
      const t = s / steps;
      const lat = p1.lat + (p2.lat - p1.lat) * t;
      const lon = p1.lng + (p2.lng - p1.lng) * t;
      state.location = { lat, lon };
      await sendGps(lat, lon, device, method, deviceIp);
      await new Promise(r => setTimeout(r, interval));
    }
  }
  state.simRunning = false;
}

app.post('/api/simulate', (req, res) => {
  const { waypoints = [], speed = 60, device_id, method = 'auto', device_ip } = req.body;
  if (waypoints.length < 2) return res.json({ ok: false, err: 'Need at least 2 waypoints' });

  state.simRunning = false;
  setTimeout(() => {
    state.simRunning = true;
    runSim(waypoints, speed, device_id || null, method, device_ip || null);
  }, 100);

  res.json({ ok: true });
});

app.delete('/api/simulate', (req, res) => {
  state.simRunning = false;
  res.json({ ok: true });
});

app.get('/api/simulate/status', (req, res) =>
  res.json({ running: state.simRunning, location: state.location }));

// ── Android app connection endpoints ─────────────────────────────────────────
// Resolves which host to reach the Android app on
async function appHost(method, deviceId, deviceIp) {
  if (method === 'app_wifi') return { ok: !!deviceIp, host: deviceIp, err: deviceIp ? '' : 'Device IP required' };
  // ADB forward: set up once, then reach via localhost
  const fwd = await runAdb(['forward', 'tcp:8888', 'tcp:8888'], deviceId || null);
  return { ok: fwd.ok || fwd.out.includes('8888'), host: '127.0.0.1', err: fwd.ok ? '' : fwd.err };
}

// POST /api/connect — set up ADB forward (if needed) + ping the app
app.post('/api/connect', async (req, res) => {
  try {
    const { device_id, method = 'app', device_ip } = req.body || {};
    const resolved = await appHost(method, device_id, device_ip);
    if (!resolved.ok) return res.json({ ok: false, err: resolved.err });
    const r = await httpGet(resolved.host, 8888, '/status');
    res.json({ ok: r.ok, host: resolved.host, data: r.data, err: r.err || '' });
  } catch (e) {
    res.json({ ok: false, err: e.message });
  }
});

// GET /api/app-status — poll the Android app's /status
app.get('/api/app-status', async (req, res) => {
  try {
    const { method = 'app', device_ip = '' } = req.query;
    const host = method === 'app_wifi' && device_ip ? device_ip : '127.0.0.1';
    const r = await httpGet(host, 8888, '/status');
    res.json({ ok: r.ok, data: r.data, err: r.err || '' });
  } catch (e) {
    res.json({ ok: false, data: null, err: e.message });
  }
});

// ── Nominatim geocoding proxy ─────────────────────────────────────────────────
app.get('/api/geocode', (req, res) => {
  const q = (req.query.q || '').trim();
  if (!q) return res.json([]);

  const params = new URLSearchParams({ q, format: 'json', limit: '5', addressdetails: '0' });
  const url = `https://nominatim.openstreetmap.org/search?${params}`;

  https.get(url, {
    headers: {
      'User-Agent': 'GPS-Mock-Tool/1.0 (local-dev)',
      'Accept-Language': 'en',
    }
  }, apiRes => {
    let data = '';
    apiRes.on('data', chunk => data += chunk);
    apiRes.on('end', () => {
      try { res.json(JSON.parse(data)); }
      catch (_) { res.status(500).json({ error: 'Parse error' }); }
    });
  }).on('error', e => res.status(500).json({ error: e.message }));
});

// ── Global error handler (must have 4 params for Express to treat as error middleware)
// eslint-disable-next-line no-unused-vars
app.use((err, req, res, next) => {
  console.error('[Error]', err.message);
  res.status(500).json({ ok: false, err: err.message });
});

// ── Start ─────────────────────────────────────────────────────────────────────
const PORT = 5000;
app.listen(PORT, () => {
  console.log('\n' + '='.repeat(52));
  console.log('  GPS Mock Tool  (Node.js)');
  console.log(`  ADB : ${ADB}`);
  console.log(`  URL : http://localhost:${PORT}`);
  console.log('='.repeat(52) + '\n');
});
