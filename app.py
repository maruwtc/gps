import subprocess
import threading
import time
import math
import sys
import os
import urllib.request
import urllib.parse
import json
from flask import Flask, render_template, jsonify, request

app = Flask(__name__)

# ── Global state ──────────────────────────────────────────────────────────────
_state = {
    'location': {'lat': 22.3193, 'lon': 114.1694},
    'sim_running': False,
    'sim_thread': None,
}

# ── ADB discovery ─────────────────────────────────────────────────────────────
def _find_adb():
    if sys.platform == 'win32':
        sdk_dirs = [
            os.path.expanduser('~/AppData/Local/Android/Sdk/platform-tools'),
            r'C:\Android\sdk\platform-tools',
            r'C:\android-sdk\platform-tools',
        ]
        for d in sdk_dirs:
            p = os.path.join(d, 'adb.exe')
            if os.path.exists(p):
                return p
    else:
        sdk_dirs = [
            os.path.expanduser('~/Android/Sdk/platform-tools'),
            '/usr/local/bin',
            '/opt/android-sdk/platform-tools',
        ]
        for d in sdk_dirs:
            p = os.path.join(d, 'adb')
            if os.path.exists(p):
                return p

    for name in (['adb.exe', 'adb'] if sys.platform == 'win32' else ['adb']):
        try:
            r = subprocess.run([name, 'version'], capture_output=True, timeout=5)
            if r.returncode == 0:
                return name
        except (FileNotFoundError, subprocess.TimeoutExpired, OSError):
            pass
    return None

_ADB = _find_adb()
_NO_WIN = getattr(subprocess, 'CREATE_NO_WINDOW', 0)


def _run(args, device=None):
    if not _ADB:
        return {'ok': False, 'out': '', 'err': 'ADB not found. Add Android platform-tools to PATH.'}
    cmd = [_ADB] + (['-s', device] if device else []) + list(args)
    try:
        r = subprocess.run(cmd, capture_output=True, text=True, timeout=15,
                           creationflags=_NO_WIN)
        return {'ok': r.returncode == 0, 'out': r.stdout.strip(), 'err': r.stderr.strip()}
    except subprocess.TimeoutExpired:
        return {'ok': False, 'out': '', 'err': 'ADB timed out'}
    except Exception as e:
        return {'ok': False, 'out': '', 'err': str(e)}


def _send_gps(lat, lon, device, method):
    """Try to push GPS coordinates to Android via ADB. Returns (result, method_used)."""
    ls, os_ = f'{lat:.7f}', f'{lon:.7f}'

    if method in ('auto', 'emulator'):
        # geo fix <longitude> <latitude>  (note: lon first)
        r = _run(['emu', 'geo', 'fix', os_, ls], device)
        if r['ok'] or method == 'emulator':
            return r, 'emulator'

    if method in ('auto', 'shell'):
        r = _run(['shell', 'geo', 'fix', os_, ls], device)
        if r['ok'] or method == 'shell':
            return r, 'shell'

    if method in ('auto', 'intent'):
        # Broadcast to Fake GPS / Lexa-style apps
        r = _run(['shell', 'am', 'broadcast',
                  '-a', 'com.lexa.fakegps.MOCK_LOCATION',
                  '--ef', 'lat', ls, '--ef', 'lng', os_], device)
        return r, 'intent'

    return {'ok': False, 'out': '', 'err': 'No method configured'}, 'none'


# ── Flask routes ──────────────────────────────────────────────────────────────
@app.route('/')
def index():
    loc = _state['location']
    return render_template('index.html', init_lat=loc['lat'], init_lon=loc['lon'])


@app.route('/api/adb')
def api_adb():
    return jsonify({'found': bool(_ADB), 'path': _ADB or ''})


@app.route('/api/devices')
def api_devices():
    r = _run(['devices', '-l'])
    if not r['ok'] and not r['out']:
        return jsonify({'devices': [], 'error': r['err']})
    devices = []
    for line in r['out'].split('\n'):
        parts = line.split()
        if len(parts) >= 2 and parts[1] == 'device':
            did = parts[0]
            nm = _run(['shell', 'getprop', 'ro.product.model'], did)
            devices.append({'id': did, 'name': nm['out'] or did})
    return jsonify({'devices': devices})


@app.route('/api/location', methods=['GET'])
def api_location_get():
    return jsonify(_state['location'])


@app.route('/api/location', methods=['POST'])
def api_location_post():
    d = request.get_json()
    lat = float(d['lat'])
    lon = float(d['lon'])
    device = d.get('device_id') or None
    method = d.get('method', 'auto')
    _state['location'] = {'lat': lat, 'lon': lon}
    r, used = _send_gps(lat, lon, device, method)
    return jsonify({**r, 'method_used': used})


@app.route('/api/simulate', methods=['POST'])
def api_simulate_start():
    d = request.get_json()
    wps = d.get('waypoints', [])   # [{lat, lng}, ...]
    speed = max(1.0, float(d.get('speed', 60)))
    device = d.get('device_id') or None
    method = d.get('method', 'auto')

    if len(wps) < 2:
        return jsonify({'ok': False, 'err': 'Need at least 2 waypoints'})

    if _state['sim_running']:
        _state['sim_running'] = False
        if _state['sim_thread']:
            _state['sim_thread'].join(timeout=2)

    def _haversine(a, b):
        R = 6371000
        f1, f2 = math.radians(a['lat']), math.radians(b['lat'])
        df = math.radians(b['lat'] - a['lat'])
        dl = math.radians(b['lng'] - a['lng'])
        x = math.sin(df/2)**2 + math.cos(f1)*math.cos(f2)*math.sin(dl/2)**2
        return 2 * R * math.asin(math.sqrt(x))

    def _run_sim():
        _state['sim_running'] = True
        ms = speed * 1000 / 3600   # speed in m/s
        interval = 1.0              # update every 1 second
        dps = ms * interval         # meters per update step

        for i in range(len(wps) - 1):
            if not _state['sim_running']:
                break
            p1, p2 = wps[i], wps[i + 1]
            dist = _haversine(p1, p2)
            steps = max(1, int(dist / dps))
            for s in range(steps + 1):
                if not _state['sim_running']:
                    break
                t = s / steps
                lat = p1['lat'] + (p2['lat'] - p1['lat']) * t
                lon = p1['lng'] + (p2['lng'] - p1['lng']) * t
                _state['location'] = {'lat': lat, 'lon': lon}
                _send_gps(lat, lon, device, method)
                time.sleep(interval)

        _state['sim_running'] = False

    t = threading.Thread(target=_run_sim, daemon=True)
    _state['sim_thread'] = t
    t.start()
    return jsonify({'ok': True})


@app.route('/api/simulate', methods=['DELETE'])
def api_simulate_stop():
    _state['sim_running'] = False
    return jsonify({'ok': True})


@app.route('/api/simulate/status')
def api_simulate_status():
    return jsonify({'running': _state['sim_running'], 'location': _state['location']})


@app.route('/api/geocode')
def api_geocode():
    q = request.args.get('q', '').strip()
    if not q:
        return jsonify([])
    url = 'https://nominatim.openstreetmap.org/search?' + urllib.parse.urlencode({
        'q': q, 'format': 'json', 'limit': '5', 'addressdetails': '0'
    })
    req = urllib.request.Request(url, headers={
        'User-Agent': 'GPS-Mock-Tool/1.0 (local-dev)',
        'Accept-Language': 'en'
    })
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            return jsonify(json.loads(resp.read()))
    except Exception as e:
        return jsonify({'error': str(e)}), 500


if __name__ == '__main__':
    print(f'\n{"=" * 52}')
    print('  GPS Mock Tool')
    print(f'  ADB : {_ADB or "NOT FOUND — install Android platform-tools"}')
    print('  URL : http://localhost:5000')
    print(f'{"=" * 52}\n')
    app.run(host='0.0.0.0', port=5000, debug=False, threaded=True)
