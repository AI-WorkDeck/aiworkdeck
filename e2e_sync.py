"""Vault A2 end-to-end against a local website dev server. Synthetic data only."""
import json, os, pathlib, subprocess, time, urllib.request

A, B = 'http://127.0.0.1:19701', 'http://127.0.0.1:19702'
RA = pathlib.Path('/tmp/vaulta1/h-admin/AI WorkDeck Vault/Acme Legal QA')
RB = pathlib.Path('/tmp/vaulta1/h-member/AI WorkDeck Vault/Acme Legal QA')
results = []


def call(base, path, method='GET', body=None):
    req = urllib.request.Request(base + path, method=method,
                                 data=None if body is None else json.dumps(body).encode(),
                                 headers={'Content-Type': 'application/json'})
    try:
        with urllib.request.urlopen(req, timeout=600) as r:
            return r.status, json.loads(r.read() or b'{}')
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read() or b'{}')


def sync(base):
    return call(base, '/api/vault/sync/now', 'POST', {})[1]['data']


def check(name, ok, detail=''):
    results.append((name, ok, detail))
    print(('PASS ' if ok else 'FAIL ') + name + ((' :: ' + str(detail)) if detail and not ok else ''))


def write(root, rel, text):
    p = root / rel
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(text, encoding='utf-8')


def read(root, rel):
    p = root / rel
    return p.read_text(encoding='utf-8') if p.exists() else None


# 1. admin creates notes + attachment + team memory; member pulls them
call(A, '/api/vault/create', 'POST', {'path': 'Clients/Acme.md', 'content': '# Acme\n\nClient since 2024.\n'})
call(A, '/api/vault/create', 'POST', {'path': 'Memo.md', 'content': 'line1\nline2\nline3\n'})
call(A, '/api/vault/create', 'POST', {'path': 'AI Memory/preferences.md', 'content': '# Preferences\nUse formal Chinese.\n'})
(RA / 'Attachments').mkdir(exist_ok=True)
(RA / 'Attachments' / 'seal.png').write_bytes(bytes(range(256)) * 40)
time.sleep(1)
s = sync(A)
check('admin sync idle and role admin', s['state'] == 'idle' and s['role'] == 'admin', s)
s = sync(B)
check('member pulled notes and attachment',
      read(RB, 'Clients/Acme.md') == '# Acme\n\nClient since 2024.\n'
      and (RB / 'Attachments' / 'seal.png').read_bytes() == bytes(range(256)) * 40, s)
check('member role member', s['role'] == 'member', s)

# 2. both edit different lines (as Obsidian would, directly on disk) -> merged on both
write(RA, 'Memo.md', 'line1 by admin\nline2\nline3\n')
write(RB, 'Memo.md', 'line1\nline2\nline3 by member\n')
sync(A); sync(B); sync(A)
merged = 'line1 by admin\nline2\nline3 by member\n'
check('line-level 3-way merge on both', read(RA, 'Memo.md') == merged and read(RB, 'Memo.md') == merged,
      (read(RA, 'Memo.md'), read(RB, 'Memo.md')))

# 3. same-line conflict -> conflict copy, nothing lost
write(RA, 'Memo.md', 'line1 FINAL A\nline2\nline3 by member\n')
write(RB, 'Memo.md', 'line1 FINAL B\nline2\nline3 by member\n')
sync(A); sb = sync(B); sync(A)
copies = sb.get('conflicts', [])
check('same-line conflict keeps both versions',
      read(RB, 'Memo.md') == 'line1 FINAL A\nline2\nline3 by member\n' and copies
      and read(RB, copies[0]) == 'line1 FINAL B\nline2\nline3 by member\n' and read(RA, copies[0]) is not None, sb)

# 4. lock: admin locks Clients; member cannot write; editor read-only
st, lk = call(A, '/api/vault/sync/lock', 'POST', {'folder': 'Clients', 'locked': True})
check('admin can lock a folder', st == 200, lk)
sync(B)
n = call(B, '/api/vault/note?path=Clients/Acme.md')[1]['data']
check('locked note is read-only for the member', n['readOnly'] and n['readOnlyReason'] == 'folder_locked', n)
st, w = call(B, '/api/vault/note', 'PUT', {'path': 'Clients/Acme.md', 'content': 'hack', 'expectedRevision': n['revision']})
check('member write into locked folder refused', st == 400 and w.get('error') == 'folder_locked', (st, w))
st, w = call(B, '/api/vault/sync/lock', 'POST', {'folder': 'Clients', 'locked': False})
check('member cannot unlock', st == 403, (st, w))
write(RB, 'Clients/Acme.md', 'edited in Obsidian by member\n')
sb = sync(B)
check('member edit in locked folder is reported, not pushed',
      any(p['reason'] == 'folder_locked' for p in sb['problems']), sb)
sync(A)
check('server copy unchanged (admin still sees original)', read(RA, 'Clients/Acme.md') == '# Acme\n\nClient since 2024.\n')
call(A, '/api/vault/sync/lock', 'POST', {'folder': 'Clients', 'locked': False})
write(RB, 'Clients/Acme.md', '# Acme\n\nClient since 2024.\n')  # member discards the local edit

# 5. history + revert (member restores an older Memo.md)
h = call(B, '/api/vault/sync/history?path=Memo.md')[1]['data']['revisions']
check('history lists all revisions newest first', len(h) >= 4 and h[0]['id'] > h[-1]['id'], len(h))
first = h[-1]['id']
s = call(B, '/api/vault/sync/revert', 'POST', {'path': 'Memo.md', 'revision': first})[1]['data']
sync(A)
check('revert restores the first version on both', read(RB, 'Memo.md') == 'line1\nline2\nline3\n'
      and read(RA, 'Memo.md') == 'line1\nline2\nline3\n', (read(RA, 'Memo.md'), read(RB, 'Memo.md')))

# 6. rename while the other edits
call(A, '/api/vault/create', 'POST', {'path': 'Draft.md', 'content': 'para1\npara2\n'})
sync(A); sync(B)
os.rename(RA / 'Draft.md', RA / 'Final.md')
write(RB, 'Draft.md', 'para1\npara2 edited by member\n')
sync(B); sync(A); sync(B)
check('rename + concurrent edit converge on the new name',
      read(RA, 'Final.md') == 'para1\npara2 edited by member\n' and read(RB, 'Final.md') == read(RA, 'Final.md')
      and read(RA, 'Draft.md') is None and read(RB, 'Draft.md') is None,
      (read(RA, 'Final.md'), read(RB, 'Final.md'), read(RB, 'Draft.md')))

# 7. team memory: member's memory tools read/write <vault>/AI Memory/
st, spaces = call(B, '/api/ai/memory/spaces')
team = [x for x in spaces.get('data', []) if x.get('scope') == 'team'] if st == 200 else []
check('team memory space is the synced vault', team and team[0]['id'].startswith('team:') and team[0]['available'], (st, spaces))
if team:
    sid = team[0]['id']
    st, files = call(B, '/api/ai/memory/files?spaceId=' + sid)
    names = [f['path'] for f in files.get('data', [])] if st == 200 else []
    check('memory lists AI Memory/ notes', 'preferences.md' in names, (st, files))

# 8. offline queue: stop the website, edit, come back
subprocess.run(['kill', open('/tmp/vaulta1/web.pid').read().strip()])
time.sleep(2)
write(RB, 'Offline note.md', 'written while offline\n')
s = sync(B)
check('offline is reported and edits are kept', s['state'] == 'offline' and read(RB, 'Offline note.md'), s)
web = subprocess.Popen('cd /tmp/vaulta1/web && PATH=/opt/homebrew/opt/node@22/bin:$PATH exec npx next dev -p 19810 -H 127.0.0.1 >> /tmp/vaulta1/web-dev.log 2>&1',
                       shell=True)
open('/tmp/vaulta1/web.pid', 'w').write(str(web.pid))
for _ in range(60):
    try:
        urllib.request.urlopen('http://127.0.0.1:19810/', timeout=5)
        break
    except Exception:
        time.sleep(2)
s = sync(B); sync(A)
check('queued offline edit syncs when back online', s['state'] == 'idle' and read(RA, 'Offline note.md') == 'written while offline\n', s)

# 9. 1000-file vault
for i in range(1000):
    write(RA, f'Bulk/folder{i % 20}/note{i}.md', f'note {i}\n')
t0 = time.time(); s = sync(A); ta = time.time() - t0
t0 = time.time(); sync(B); tb = time.time() - t0
cnt = sum(1 for _ in (RB / 'Bulk').rglob('*.md'))
t0 = time.time(); s2 = sync(A); tn = time.time() - t0
check('1000-file vault reaches the other member', cnt == 1000, cnt)
check('idle resync pushes nothing', s2['pushed'] == 0, s2)
print(f'timings: push 1000 {ta:.1f}s, pull 1000 {tb:.1f}s, idle resync {tn:.1f}s')

# 10. sign-out keeps local files
call(B, '/api/account/disconnect', 'POST', {})
s = call(B, '/api/vault/sync/status')[1]['data']
check('sign-out stops sync and keeps local files', s['state'] == 'signed_out' and read(RB, 'Memo.md') is not None, s)

print(f"\n{sum(1 for r in results if r[1])}/{len(results)} passed")
