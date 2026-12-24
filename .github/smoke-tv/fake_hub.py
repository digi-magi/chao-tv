"""A stand-in for the house hub with the real hub's rules (newest wins, tombstones, `since` = receive time).
Usage: fake_hub.py <log.json>. Listens on 127.0.0.1:7000. Titles are public examples."""
import json, sys, time, threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs
LOG = sys.argv[1]
now = lambda: int(time.time() * 1000)
T0 = now() - 40 * 86_400_000
MOVIES = ['tt0111161', 'tt0068646', 'tt0468569', 'tt0071562', 'tt0050083', 'tt0108052', 'tt0167260', 'tt0110912',
          'tt0120737', 'tt0060196', 'tt0109830', 'tt0137523', 'tt0167261', 'tt1375666', 'tt0080684', 'tt0133093',
          'tt0099685', 'tt0073486', 'tt0114369', 'tt0038650', 'tt0047478', 'tt0102926', 'tt0317248', 'tt0120815',
          'tt0118799', 'tt0120689', 'tt0816692', 'tt0076759', 'tt0103064', 'tt0088763', *(f'tt999999999{n}' for n in range(8))]  # last eight: unknown to Cinemeta
rows = {'progress': {}, 'library': {}, 'watched': {}}
def seed(table, key, stamp, **body): rows[table][key] = (now(), dict(key=key, updatedAt=stamp, **body))
for i, m in enumerate(MOVIES):
    t = T0 + i * 3_600_000
    seed('library', f'movie:{m}', t, id=m, type='movie', name=f'Movie {i}', addedAt=t)
    seed('progress', m, t, record=dict(progressKey=m, contentId=m, contentType='movie', videoId=m, position=900.0,
                                       duration=6000.0, lastWatchedAt=t, isPendingPush=False))
for s in range(1, 6):
    for e in range(1, 14 if s > 1 else 8):
        t = T0 + (s * 20 + e) * 60_000
        seed('watched', f'series:tt0903747:{s}:{e}', t, id='tt0903747', type='series', name='Breaking Bad', season=s, episode=e, watchedAt=t)
data = dict(seeded={t: len(r) for t, r in rows.items()}, pulls=[], puts=[], states=0, live={})
lock = threading.Lock()
def save():
    data['live'] = {t: sum(1 for _, i in r.values() if not i.get('deleted')) for t, r in rows.items()}
    json.dump(data, open(LOG, 'w'), indent=1)
class H(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def reply(self, obj, code=200):
        b = json.dumps(obj).encode(); self.send_response(code)
        self.send_header('Content-Type', 'application/json'); self.send_header('Content-Length', str(len(b))); self.end_headers(); self.wfile.write(b)
    def body(self): return json.loads(self.rfile.read(int(self.headers.get('Content-Length', 0))) or b'{}')
    def do_GET(self):
        u = urlparse(self.path); q = parse_qs(u.query); p = u.path
        if p == '/manifest.json':
            return self.reply(dict(id='smoke.cache', version='1.0.0', name='Smoke Cache', description='test', resources=['stream'], types=['movie', 'series'], catalogs=[], idPrefixes=['tt']))
        if p == '/chaotv/devices': return self.reply([])
        if p == '/chaotv/seasonal': return self.reply(dict(active=False, metas=[]))
        if p == '/chaotv/link/poll': time.sleep(20); return self.reply(dict(commands=[]))
        t = p.removeprefix('/chaotv/')
        if t in rows:
            since = int(q.get('since', ['0'])[0])
            with lock:
                items = [i for r, i in rows[t].values() if r > since]
                data['pulls'].append([now(), t, since, len(items)]); save()
                return self.reply(dict(now=now(), items=items))
        if p.startswith('/stream/'): return self.reply(dict(streams=[]))
        self.reply({}, 404)
    def do_PUT(self):
        b = self.body(); t = self.path.removeprefix('/chaotv/'); items = b.get('items', [])
        with lock:
            for i in items:
                old = rows[t].get(i['key'])
                if old and old[1]['updatedAt'] >= i['updatedAt']: continue
                rows[t][i['key']] = (now(), i)
            data['puts'].append(dict(at=now(), table=t, changed=[i['key'] for i in items if not i.get('deleted')],
                                     deleted=[i['key'] for i in items if i.get('deleted')])); save()
        self.reply(dict(now=now(), accepted=len(items)))
    def do_POST(self):
        self.body()
        with lock: data['states'] += 1; save()
        self.reply(dict(ok=True))
ThreadingHTTPServer(('127.0.0.1', 7000), H).serve_forever()
