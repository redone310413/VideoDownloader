# Makes yt-dlp small and quick to load: its main parts are compiled, rarely used sites stay packed text.
# argv: official yt-dlp file, file to write. Runs on the phone for updates, and in native/engine.py.
import hashlib, importlib.util, marshal, re, sys, zipfile

# Compiled code packs twice as large as text. Reading one text site takes a few hundredths of a second.
TEXT = re.compile(r'yt_dlp/extractor/(?!(youtube/.*|common|generic|lazy_extractors|extractors|__init__|commonmistakes|commonprotocols|unsupported|openload|'
                  r'facebook|instagram|tiktok|twitter|pinterest|linkedin|twitch|bluesky|streamable|soundcloud|reddit|vimeo|dailymotion|bilibili|vk|adobepass|afreecatv)\.py$)')


def pyc(source, name):
    return importlib.util.MAGIC_NUMBER + bytes(12) + marshal.dumps(compile(source, name, 'exec', dont_inherit=True))


def put(z, name, data, how=zipfile.ZIP_DEFLATED):
    i = zipfile.ZipInfo(name, (2020, 1, 1, 0, 0, 0))
    i.compress_type = how
    i.external_attr = 0o644 << 16
    z.writestr(i, data, compresslevel=9)


def pack(src, dst):
    with open(src, 'rb') as f:
        sha = hashlib.sha256(f.read()).hexdigest()
    with zipfile.ZipFile(src) as z, zipfile.ZipFile(dst, 'w') as o:
        for i in z.infolist():
            if i.is_dir():
                continue
            n, d = i.filename, z.read(i)
            if n.endswith('.py') and not TEXT.match(n):
                n, d = n + 'c', pyc(d, n)
            # This one is large and needed at every start.
            put(o, n, d, zipfile.ZIP_STORED if n.endswith('lazy_extractors.pyc') else zipfile.ZIP_DEFLATED)
        o.comment = sha.encode()  # tells which official file this is


def check(path):
    """A new version is only used if it really loads here."""
    sys.path.insert(0, path)
    import yt_dlp
    from yt_dlp.extractor import get_info_extractor
    if not yt_dlp.__file__.startswith(path):
        raise ImportError('wrong copy loaded')
    for s in 'Youtube', 'Facebook', 'Instagram', 'TikTok', 'Generic':
        get_info_extractor(s)
    with yt_dlp.YoutubeDL(yt_dlp.parse_options(['-J', '--ignore-config']).ydl_opts):
        pass
    print('works', yt_dlp.version.__version__)


if __name__ == '__main__':
    pack(*sys.argv[1:3])
    check(sys.argv[2])
