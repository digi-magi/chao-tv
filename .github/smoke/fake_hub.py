"""A stand-in for the house hub: enough of /chaotv to exercise sync and the agent link.
Usage: fake_hub.py <log.json>. Listens on 127.0.0.1:7000. Titles are public examples."""
import json, sys, time, threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs
LOG = sys.argv[1]
now = lambda: int(time.time() * 1000)
T0 = now() - 86_400_000
def prog(id, kind, pos, dur, season=None, episode=None):
    key = f'{id}_s{season}e{episode}' if season else id
    rec = dict(progressKey=key, contentId=id, contentType=kind, videoId=f'{id}:{season}:{episode}' if season else id,
               position=pos, duration=dur, lastWatchedAt=T0 + .25, isPendingPush=False)
    if season: rec.update(season=season, episode=episode)
    return dict(key=key, updatedAt=T0, record=rec)
SEED = {
    'progress': [prog('tt1254207', 'movie', 200.5, 596.0), prog('tt0903747', 'series', 900.0, 3480.0, 1, 2)],
    'library': [dict(key='movie:tt1254207', updatedAt=T0, id='tt1254207', type='movie', name='Big Buck Bunny', addedAt=T0)],
    'watched': [dict(key='series:tt0903747:1:1', updatedAt=T0, id='tt0903747', type='series', name='Breaking Bad', season=1, episode=1, watchedAt=T0)],
}
COMMANDS = [
    ('status', {}), ('addons', {}), ('library', dict(id='tt0063350', type='movie')),
    ('watched', dict(id='tt0063350', type='movie')), ('open', dict(id='tt0903747', type='series')),
    ('status', {}), ('back', {}), ('tab', dict(name='library')), ('status', {}),
    ('tab', dict(name='settings')), ('home', {}), ('continue', {}), ('library', dict(id='tt0063350', type='movie', action='remove')),
    ('setting', dict(key='autoPlay')), ('sync', {}),
]
data = dict(pulls=[], puts=[], results=[], states=[], devices=[])
lock = threading.Lock(); sent = [0]
def save(): json.dump(data, open(LOG, 'w'), indent=1)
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
        if p == '/chaotv/seasonal':
            return self.reply(dict(active=True, id='xmas', title='Christmas Movies', metas=[
                dict(id='tt0319343', type='movie', name='Elf', releaseInfo='2003', poster='https://images.metahub.space/poster/medium/tt0319343/img'),
                dict(id='tt0099785', type='movie', name='Home Alone', releaseInfo='1990', poster='https://images.metahub.space/poster/medium/tt0099785/img')]))
        if p == '/chaotv/link/poll':
            with lock:
                data['devices'].append(q.get('device', ['?'])[0]); i = sent[0]
                ready = i < len(COMMANDS); sent[0] += ready; save()
            if ready:
                time.sleep(4); cmd, args = COMMANDS[i]
                return self.reply(dict(commands=[dict(id=f'{i}-{cmd}', cmd=cmd, args=args)]))
            time.sleep(20); return self.reply(dict(commands=[]))
        for t in SEED:
            if p == f'/chaotv/{t}':
                since = int(q.get('since', ['0'])[0])
                with lock: data['pulls'].append([t, since]); save()
                return self.reply(dict(now=now(), items=SEED[t] if since == 0 else []))
        if p.startswith('/stream/'): return self.reply(dict(streams=[]))
        self.reply({}, 404)
    def do_PUT(self):
        b = self.body()
        with lock: data['puts'].append([self.path, b]); save()
        self.reply(dict(now=now(), accepted=len(b.get('items', []))))
    def do_POST(self):
        b = self.body()
        with lock: data['results' if self.path.endswith('result') else 'states'].append(b); save()
        self.reply(dict(ok=True))
ThreadingHTTPServer(('127.0.0.1', 7000), H).serve_forever()
