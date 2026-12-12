# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Character-level tracked-change model of a .docx, and the AI-edit invariants (ai-tracked-redlines.mjs).

model(docx) -> list of paragraphs: {"mark": [attr...], "chars": [[ch, [attr...]], ...]}
  attr = "ins|author|date" or "del|author|date" for every w:ins / w:del around the text (nested ones too);
  mark = the paragraph mark's own w:ins / w:del (w:pPr/w:rPr).
Not modelled: w:moveFrom / w:moveTo count as plain text (no attribution), formatting changes (w:rPrChange /
w:pPrChange) are ignored, and text-box text (w:txbxContent) is folded into the anchoring paragraph's chars.
The fixtures used by ai-tracked-redlines.mjs contain none of these.

usage:
  python3 -I _redline-model.py judge <pre.docx> <post.docx> <ai-author> <expected-inserted-text or ''>
  python3 -I _redline-model.py same <a.docx> <b.docx>
Prints one JSON line: {"ok": bool, "problems": [...], ...}.
"""
import json
import sys
import zipfile
import xml.etree.ElementTree as ET

W = '{http://schemas.openxmlformats.org/wordprocessingml/2006/main}'


def attr(el, kind):
    return '%s|%s|%s' % (kind, el.get(W + 'author', ''), el.get(W + 'date', ''))


def walk(el, stack, out):
    for c in el:
        tag = c.tag
        if tag in (W + 'ins', W + 'del'):
            walk(c, stack + [attr(c, tag[len(W):])], out)
        elif tag in (W + 't', W + 'delText'):
            for ch in (c.text or ''):
                out.append([ch, sorted(stack)])
        elif tag == W + 'tab':
            out.append(['\t', sorted(stack)])
        elif tag == W + 'pPr':
            continue
        else:
            walk(c, stack, out)


def model(path):
    root = ET.fromstring(zipfile.ZipFile(path).read('word/document.xml'))
    body = root.find(W + 'body')
    paras = []
    for p in body.iter(W + 'p'):
        mark = []
        rpr = p.find(W + 'pPr/' + W + 'rPr')
        if rpr is not None:
            for k in ('ins', 'del'):
                m = rpr.find(W + k)
                if m is not None:
                    mark.append(attr(m, k))
        chars = []
        walk(p, [], chars)
        paras.append({'mark': sorted(mark), 'chars': chars})
    return paras


def flat(paras):
    """One sequence: every char, then a paragraph-mark token per paragraph."""
    seq = []
    for i, p in enumerate(paras):
        seq.extend(p['chars'])
        seq.append(['¶', p['mark']])
    return seq


def is_ai(a, ai):
    return a.split('|')[1] == ai


def visible(paras):
    return '\n'.join(''.join(ch for ch, at in p['chars'] if not any(a.startswith('del|') for a in at)) for p in paras)


def judge(pre_p, post_p, ai, want_ins):
    problems = []
    pre, post = flat(model(pre_p)), flat(model(post_p))
    # Drop what the AI inserted; what is left must be the pre-op document char for char.
    kept, inserted = [], ''
    for ch, at in post:
        ins_ai = [a for a in at if a.startswith('ins|') and is_ai(a, ai)]
        if ins_ai:
            if ch != '¶':
                inserted += ch
            continue
        kept.append([ch, at])
    if [c for c, _ in kept] != [c for c, _ in pre]:
        a, b = ''.join(c for c, _ in pre), ''.join(c for c, _ in kept)
        i = next((k for k in range(min(len(a), len(b))) if a[k] != b[k]), min(len(a), len(b)))
        problems.append('text lost or added outside AI insertions at char %d: pre %r / post %r' % (i, a[i - 15:i + 25], b[i - 15:i + 25]))
    ai_del = 0
    for (ch, at0), (_, at1) in zip(pre, kept):
        rest = [a for a in at1 if not (a.startswith('del|') and is_ai(a, ai))]
        if rest != at0:
            problems.append('attribution changed on %r: %s -> %s' % (ch, at0, at1))
            if len(problems) > 12:
                break
        if len(rest) != len(at1):
            ai_del += 1
    known = {x for _, ats in pre for x in ats}
    for ch, at in post:
        for a in at:
            if a not in known and not is_ai(a, ai):
                problems.append('new change not under the AI author: %s on %r' % (a, ch))
                break
    if want_ins and want_ins not in inserted:
        problems.append('AI insertion %r missing (inserted %r)' % (want_ins, inserted))
    if not want_ins and ai_del == 0:
        problems.append('no AI deletion recorded')
    return {'ok': not problems, 'problems': problems[:14], 'aiDeleted': ai_del, 'aiInserted': inserted,
            'paras': [len(model(pre_p)), len(model(post_p))]}


AI_AUTHORS = ('AI WorkDeck', 'Claude Code · MCP')


def undated_ai(paras):
    # Redo re-stamps the AI's own changes with the redo time; other authors' dates must stay exact.
    def fix(t):
        kind, author, _ = (t.split('|', 2) + ['', ''])[:3]
        return '%s|%s|' % (kind, author) if author in AI_AUTHORS else t
    for p in paras:
        p['chars'] = [(c, [fix(t) for t in at]) for c, at in p['chars']]
        p['mark'] = [fix(t) for t in p['mark']]
    return paras


def same(a_p, b_p):
    a, b = undated_ai(model(a_p)), undated_ai(model(b_p))
    if a == b:
        return {'ok': True, 'problems': [], 'paras': [len(a), len(b)]}
    probs = []
    if len(a) != len(b):
        probs.append('paragraph count %d -> %d' % (len(a), len(b)))
    for i, (x, y) in enumerate(zip(a, b)):
        if x != y:
            vx = ''.join(c if not any(t.startswith('del|') for t in at) else '{-%s}' % c for c, at in x['chars'])
            vy = ''.join(c if not any(t.startswith('del|') for t in at) else '{-%s}' % c for c, at in y['chars'])
            probs.append('P%d differs: mark %s -> %s; %r -> %r' % (i, x['mark'], y['mark'], vx[:120], vy[:120]))
            if len(probs) > 4:
                break
    return {'ok': False, 'problems': probs, 'paras': [len(a), len(b)]}


if __name__ == '__main__':
    cmd = sys.argv[1]
    if cmd == 'judge':
        print(json.dumps(judge(sys.argv[2], sys.argv[3], sys.argv[4], sys.argv[5]), ensure_ascii=False))
    elif cmd == 'same':
        print(json.dumps(same(sys.argv[2], sys.argv[3]), ensure_ascii=False))
