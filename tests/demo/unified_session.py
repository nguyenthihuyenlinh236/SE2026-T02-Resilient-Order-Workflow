"""Private terminal login and allowlisted evidence export for unified.sh."""
import hashlib, json, os, sys, time, zipfile, re
from pathlib import Path
sys.path.insert(0, str(Path.cwd() / 'tests/demo'))
import hp1
if sys.argv[1:] == ['login']:
    if not sys.stdout.isatty():
        sys.exit('Chỉ xem tại terminal riêng')
    for _ in range(300):
        d = hp1.active()
        if d and (d / 'result.txt').exists():
            sys.exit('Phiên đã kết thúc')
        if d and hp1.screen(d).get('phase') == 'LOGIN':
            f = d / 'login.json'
            if f.is_file() and (not f.is_symlink()):
                print(f.read_text())
                sys.exit(0)
        time.sleep(2)
    sys.exit('Chưa tới LOGIN')
if sys.argv[1:] != ['export']:
    sys.exit('login | export')

def check(ok):
    if not ok:
        raise RuntimeError('Evidence chưa đủ hoặc sai phiên')
d = hp1.active()
check(d and hp1.life.verified(d) == 'PASS')

def read(f):
    check(f.is_file() and (not f.is_symlink()))
    return f.read_bytes()

def digest(data):
    return hashlib.sha256(data).hexdigest()
manifest = json.loads(read(d / 'manifest.json'))
check(manifest['commit'] == os.environ['ROW_INTERACTIVE_COMMIT'])
check(manifest['tree'] == os.environ['ROW_INTERACTIVE_TREE'])
mode = os.environ.get("ROW_DEMO_MODE", "default")
for key, value in hp1.dispatch_config(mode == "fast", True, mode).items():
    check(manifest.get(key) == value)
batch = json.loads(read(d / 'batch.json'))
check(len(batch) == 6 and json.loads(read(d / 'queue.json')) == [2, 3, 4, 0, 1, 5])
files = {}

def add(f):
    files[str(f.relative_to(d))] = read(f)
for name in ['manifest.json', 'batch.json', 'queue.json', 'result.txt', 'evidence.txt', 'worker-exit.txt']:
    add(d / name)
for n in range(1, 4):
    proof = d / f'order-{n}-proof.json'
    check(json.loads(read(proof))['replayedAfterLoss'] is (n == 2))
    add(proof)
    for phase in ['PENDING', 'CONFIRMED'] + (['BEFORE-LOSS', 'LOST-202'] if n == 2 else []):
        add(d / f'order-{n}-{phase}.png')
for i, item in zip([2, 3, 4, 0, 1, 5], batch):
    check(item['result'] == 'PASS' and item['screens'] == 'OK')
    check(re.fullmatch('run-[A-Za-z0-9_-]+', item['run']))
    p = d / 'recovery' / item['run']
    check(not p.is_symlink() and (not p.parent.is_symlink()))
    sums = read(p / 'SHA256SUMS')
    check(digest(sums) == item['checksum'])
    meta = json.loads(read(p / 'run.json'))
    check(meta['id'] == i and meta['commit'] == manifest['commit'] and (meta['result'] == 'PASS'))
    for row in sums.decode().splitlines():
        h, name = row.split('  ', 1)
        check(Path(name).name == name and digest(read(p / name)) == h)
        if re.fullmatch('(final|step-[0-9]+)\\.png', name):
            add(p / name)
    check(str((p / 'final.png').relative_to(d)) in files)
    files[str(p.relative_to(d) / 'summary.json')] = json.dumps({k: meta[k] for k in ['id', 'scope', 'commit', 'tree', 'script', 'result', 'screens', 'steps', 'exit', 'orderCommit'] if k in meta}, ensure_ascii=False, indent=2).encode()
files['SHA256SUMS'] = ''.join((digest(v) + '  ' + k + '\n' for k, v in sorted(files.items()))).encode()
out = Path(os.environ.get('ROW_EVIDENCE_DIR', Path.home() / 'APP08-DEMO/evidence/66/customer')).resolve()
check(not out.is_relative_to(hp1.ROOT))
out.mkdir(parents=True, exist_ok=True)
z = out / ('66-C-' + d.name + '.zip')
with zipfile.ZipFile(z, 'x', zipfile.ZIP_DEFLATED) as a:
    for k, v in files.items():
        a.writestr(k, v)
with zipfile.ZipFile(z) as a:
    check(a.testzip() is None)
print('ZIP', z, 'SHA256', digest(z.read_bytes()))
