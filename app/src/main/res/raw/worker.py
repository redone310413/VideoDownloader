# Keeps yt-dlp loaded so that a link does not wait for Python to start.
# argv: yt-dlp file, idle seconds. One JSON request per line in, one JSON answer per line out.
import time
t0 = time.time()
import gc, json, os, select, sys
gc.disable()
out = os.fdopen(os.dup(1), 'w', encoding='utf-8')
os.dup2(2, 1)  # nothing else may write to the answer channel
import zipimport
_code, _seen = zipimport._get_module_code, {}


def once(z, name):  # Python 3.12 unpacks every file twice: to look at it and to run it
    k = z.archive, z.prefix, name
    r = _seen.pop(k, None)
    if r is None:
        r = _seen[k] = _code(z, name)
    return r


zipimport._get_module_code = once
sys.path.insert(0, sys.argv[1])
import yt_dlp
from yt_dlp.extractor import get_info_extractor
YT = get_info_extractor('Youtube')
yt_dlp.YoutubeDL._forceprint = lambda *a, **k: None  # tables for a screen that does not exist
_seen.clear()
gc.enable()
gc.freeze()
ready = time.time() - t0

KEYS = ('format_id', 'ext', 'vcodec', 'acodec', 'dynamic_range', 'tbr', 'abr', 'language_preference', 'audio_channels', 'protocol', 'url',
        'format_note', 'width', 'height', 'http_headers', 'filesize', 'filesize_approx', 'cookies')


def small(i):
    r = {k: i[k] for k in ('title', 'duration', 'thumbnail') if i.get(k) is not None}
    if i.get('entries') is not None:
        r['entries'] = [small(e) for e in i['entries'] if e]
    if i.get('formats') is not None:
        r['formats'] = [{k: f[k] for k in KEYS if k in f} for f in i['formats']]
    return r


while select.select([0], [], [], float(sys.argv[2]))[0]:
    line = sys.stdin.buffer.readline()
    if not line:
        break
    t = time.time()
    try:
        args = json.loads(line)
        opts = yt_dlp.parse_options(args).ydl_opts
        opts['ignoreerrors'] = False  # report the real reason
        # Registering 1700 other sites takes a quarter of a second on a phone.
        only = YT.suitable(args[-1])
        gc.disable()
        with yt_dlp.YoutubeDL(opts, auto_init=not only) as y:
            if only:
                y.add_info_extractor(YT())
            i = y.sanitize_info(y.extract_info(args[-1], download=False))
        a = {'info': small(i)}
    except BaseException as e:
        m = str(e) or type(e).__name__
        a = {'error': m if m.startswith('ERROR') else 'ERROR: ' + m}
    a['ready'] = round(ready * 1000)
    a['took'] = round((time.time() - t) * 1000)
    out.write(json.dumps(a) + '\n')
    out.flush()
    gc.enable()
    gc.collect()
