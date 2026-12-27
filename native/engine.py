"""Makes the small engine from the files of youtubedl-android (inside its .aar) and yt-dlp.

py -3.12 engine.py <libpython.zip.so> <python.zip.so to write> <llvm-strip> [<yt-dlp> <packed yt-dlp to write>]

Must run with Python 3.12: compiled code only works in the version that made it.
"""
import io, os, re, stat, subprocess, sys, tempfile, zipfile
assert sys.version_info[:2] == (3, 12)
LIB = 'usr/lib/python3.12/'
# Tools for developers, desktop windows, databases and music tags. Nothing in yt-dlp needs them on a phone.
DROP = re.compile(LIB + r'(test|site-packages/mutagen|idlelib|tkinter|turtledemo|lib2to3|ensurepip|pydoc_data|distutils|sqlite3|dbm|curses|venv|unittest|__pycache__|'
                  r'config-3|turtle\.py|_pydecimal\.py|_pyio\.py|_pydatetime\.py|pydoc\.py|doctest\.py|_sysconfigdata_.*\.pyc)'
                  r'|.*/(_sqlite3|_ctypes_test|_testc|_test|_xx|xxlimited|xxsubtype|_dbm|_gdbm|_crypt|ossaudiodev|_curses|_tkinter|readline)[^/]*\.so$|.*/__pycache__/')
NOT_LINKED = re.compile(r'usr/lib/(libc\+\+_shared|libsqlite3|libcrypt\.|libpython3\.so|engines-3|ossl-modules|libgdbm|lib(n?curses|ncursesw|form|menu|panel|tic|tinfo|termcap|history|readline)|quickjs)')
# Every library is stored once, under the name the others look for.
NAMES = {'libbz2.so.1.0.8': 'libbz2.so.1.0', 'libz.so.1.3.1': 'libz.so.1'}


sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), '../app/src/main/res/raw'))
sys.dont_write_bytecode = True
from pack import pack, put, pyc  # the phone uses the same code for updates


def python(src, dst, strip):
    files, std = {}, io.BytesIO()
    with zipfile.ZipFile(src) as z, zipfile.ZipFile(std, 'w') as s:
        for i in z.infolist():
            n = i.filename
            if i.is_dir() or stat.S_ISLNK(i.external_attr >> 16) or DROP.match(n) or NOT_LINKED.match(n):
                continue
            d = z.read(i)
            if d[:4] == b'\x7fELF':
                base = n.rsplit('/', 1)[1]
                v = re.fullmatch(r'(lib(?:expat|lzma)\.so\.\d+)\.[\d.]+', base)
                n = n[:-len(base)] + NAMES.get(base, v.group(1) if v else base)
                with tempfile.TemporaryDirectory() as t:
                    p = os.path.join(t, 'x.so')
                    open(p, 'wb').write(d)
                    subprocess.run([strip, '--strip-all', p], check=True)
                    d = open(p, 'rb').read()
                files[n] = d
            elif n.startswith(LIB + 'site-packages/Cryptodome/'):  # looks for its libraries beside its code
                if n.endswith('.py'):
                    files[n + 'c'] = pyc(d, n[len(LIB):])
            elif n.startswith(LIB):
                m = n[len(LIB):].removeprefix('site-packages/')
                if n.endswith('.py'):
                    # Python needs the encodings before it can unpack anything.
                    put(s, m + 'c', pyc(d, m), zipfile.ZIP_STORED if re.match('encodings/(__init__|aliases|utf_8|ascii|latin_1)[.]', m) else zipfile.ZIP_DEFLATED)
            elif n == 'usr/etc/tls/cert.pem':
                files[n] = d
    files['usr/lib/python312.zip'] = std.getvalue()
    with zipfile.ZipFile(dst, 'w') as z:
        for n, d in sorted(files.items()):
            put(z, n, d, zipfile.ZIP_STORED)  # the APK compresses it as a whole
    print(os.path.basename(dst), round(sum(map(len, files.values())) / 1e6, 1), 'MB unpacked, packed standard library', round(len(std.getvalue()) / 1e6, 2))


if __name__ == '__main__':
    python(*sys.argv[1:4])
    if len(sys.argv) > 4:
        pack(*sys.argv[4:6])
        print('yt-dlp', round(os.path.getsize(sys.argv[5]) / 1e6, 2), 'MB')
