"""Offline only. Cross-check the 36 formal receipts and export anonymous data plus a paired summary.

Usage: python3 -B benchmarks/closeout/formal/export.py RAW_DIR NEW_OUT_DIR
RAW_DIR holds manifest.json and live/ as written by experiment.py.
"""
from decimal import Decimal
from pathlib import Path
import csv
import difflib
import json
import random
import sys

import experiment  # fixes run.ORDER, run.CAP and run.W before anything is read
from experiment import run
from grade import check, digest, read_results

ARMS = 'ABC'


def save(path, rows):
    with path.open('x', newline='', encoding='utf8') as f:
        writer = csv.DictWriter(f, fieldnames=list(rows[0]), lineterminator='\n')
        writer.writeheader()
        writer.writerows(rows)


def load(path):
    return json.loads(path.read_text(encoding='utf8'))


def trial(name, case, seen):
    root = run.W/'live'/name
    data = load(root/'receipt.json')
    events = [json.loads(line) for line in (root/'agent/events.jsonl').read_text().splitlines()]

    def rows(key):
        return [e['data'] for e in events if e['event']==key]

    end, = rows('done')
    check(not rows('invalid') and not rows('missing_usage') and not rows('unresolved') and not rows('bad_args'), name)
    gateway = sorted(load(root/'gateway.json'), key=lambda r: r['t'])
    usage, requests, visible = rows('usage'), rows('request'), rows('visible')
    check(len(gateway)==len(usage)==len(requests)==len(visible)==data['requests'], name)

    results = {t['id']: t for t in rows('result')}
    evidence = {t['id']: t for t in rows('evidence')}
    check(len(results)==len(rows('tool'))==len(evidence), name)
    tools = []
    for action in rows('tool'):
        item = results.pop(action['id'])
        check(item['name']==action['name'], name)
        tools.append(dict(trial=name, request=action['at'], tool=action['name'], target=action['target'],
                          offset=action['offset'], limit=action['limit'], status=item['status'],
                          returnedLine=evidence[action['id']]['hit']))

    # Context and truncation events are logged just before the request they shape.
    effects, pending = {}, []
    for e in events:
        if e['event'] in ('context', 'truncate'):
            pending.append(e)
        if e['event']=='request':
            effects[e['data']['n']] = pending
            pending = []
    # A refused wrap-up after a hard stop can leave one unsent shaping step behind.
    check(not pending or (end["status"]!="COMPLETED" and len(pending)<=2), name)

    traces = []
    for n, (g, q, u, v) in enumerate(zip(gateway, requests, usage, visible), 1):
        check(n==q['n']==u['n']==v['n'] and g['rid'] and g['rid'] not in seen, name)
        seen.add(g['rid'])
        check(g['req']==run.MODEL and g['model']==run.MODEL.split('/')[1]
              and g['access']=='subscription' and g['status']==200, name)
        check(g['cache_write']==0 and g['cache_read']==u['cached']
              and g['in']+u['cached']==u['input'] and g['out']==u['output'], f'{name} {n}')
        ctx = [e['data'] for e in effects[n] if e['event']=='context']
        cut = [e['data'] for e in effects[n] if e['event']=='truncate']
        check(set(c['trigger'] for c in ctx) <= {'context_collapse', 'snip'} and len(cut)<=1, 'review new event type')
        traces.append(dict(trial=name, request=n, ref=digest(g['rid'].encode())[:16], kind=q['kind'],
                           original=v['original'], line=bool(v['hits']),
                           context='+'.join(c['trigger'] for c in ctx),
                           before=ctx[0]['beforeTokens'] if ctx else (cut[0]['before'] if cut else None),
                           after=ctx[-1]['afterTokens'] if ctx else (cut[0]['after'] if cut else None),
                           replaced=sum(c['clearedToolResults']+c['trimmed'] for c in ctx) + (cut[0]['count'] if cut else 0),
                           estimate=q['estimate'], input=u['input'], cached=u['cached'], uncached=g['in'],
                           output=u['output'], total=u['input']+u['output'], ms=u['ms'], credits=g['credits']))

    spec = case['allowed']
    src = root/'agent/project'/spec
    check(digest(src.read_bytes())==data['target']==digest((root/'judge'/spec).read_bytes()), name)
    patch = list(difflib.unified_diff((run.FIX/name[:2]/'project'/spec).read_text().splitlines(True),
                                      src.read_text().splitlines(True), f'a/{name}/{spec}', f'b/{name}/{spec}'))
    failed = read_results(root/'judge', case['suite'], case['originalTests'])
    hidden = read_results(root/'judge', 'CloseoutHiddenTest', 2)
    check(failed==data['failed'] and hidden==data['hiddenFailed'] and data['passed']==(not failed and not hidden), name)
    totals = {k: sum(r[k] for r in traces) for k in ('input', 'cached', 'uncached', 'output', 'total')}
    check(totals['total']==end['total']==data['tokens'], name)

    edit = next((t['request'] for t in tools if t['tool']=='edit_file'), None)
    reads = [t for t in tools if t['tool']=='read_file' and t['target'] and t['status']=='SUCCESS'
             and (edit is None or t['request']<edit)]
    line = [r['line'] for r in traces]
    gone = next((i for i, seen_line in enumerate(line) if not seen_line), None)
    ctx = rows('context')
    summary = dict(trial=name, task=name[:2], arm=name[3], passed=data['passed'],
                   originalPassed=case['originalTests']-len(failed), hiddenPassed=2-len(hidden),
                   failed='|'.join(failed+hidden), status=end['status'], reason=end['reason'],
                   requests=len(traces), firstInput=traces[0]['input'], firstOriginal=traces[0]['original'],
                   lineRequests=sum(line), lost=gone is not None,
                   recovered=gone is not None and any(line[gone:]),
                   firstEdit=edit, lineAtEdit=line[edit-1] if edit else None,
                   targetReads=len(reads), lineReads=sum(t['returnedLine'] for t in reads),
                   truncations=sum(c['count']>0 for c in rows('truncate')),
                   collapses=sum(c['trigger']=='context_collapse' for c in ctx),
                   snips=sum(c['trigger']=='snip' for c in ctx), summaries=sum(c['summarized'] for c in ctx),
                   unsentShaping=len(pending), offloads=len(rows('offload')), outputCap=sum(u['output']>=8192 for u in usage),
                   ms=events[-1]['time']-events[0]['time'], **totals,
                   credits=sum(Decimal(str(r['credits'])) for r in traces), sha256=data['target'])
    return summary, traces, tools, patch


def per_success(rows):
    wins = sum(r['passed'] for r in rows)
    return sum(r['total'] for r in rows)/wins if wins else None


def contrast(rows, tasks, a, b):
    pick = lambda arm: [r for t in tasks for r in rows if r['task']==t and r['arm']==arm]
    x, y = pick(a), pick(b)
    px, py = per_success(x), per_success(y)
    return (sum(r['passed'] for r in x)-sum(r['passed'] for r in y))/len(tasks), \
        (1-px/py) if px and py else None


def interval(values):
    values = sorted(v for v in values if v is not None)
    if not values:
        return None
    return [round(values[int(0.025*(len(values)-1))], 4), round(values[int(0.975*(len(values)-1))], 4)]


def summarize(summary):
    tasks = sorted({r['task'] for r in summary})
    arms = {}
    for arm in ARMS:
        rows = [r for r in summary if r['arm']==arm]
        inp = sum(r['input'] for r in rows)
        cached = sum(r['cached'] for r in rows)
        arms[arm] = dict(trials=len(rows), passed=sum(r['passed'] for r in rows),
                         constraints=sum(r['hiddenPassed'] for r in rows), requests=sum(r['requests'] for r in rows),
                         input=inp, cached=cached, uncached=inp-cached, output=sum(r['output'] for r in rows),
                         total=sum(r['total'] for r in rows), hitRate=round(cached/inp, 4),
                         perSuccess=round(per_success(rows)) if per_success(rows) else None,
                         credits=str(sum(r['credits'] for r in rows)),
                         partial=sum(r['status']!='COMPLETED' for r in rows),
                         outputCap=sum(r['outputCap']>0 for r in rows))
    pairs = {}
    for a, b in (('C', 'B'), ('C', 'A'), ('B', 'A')):
        outcome = {'both': 0, a: 0, b: 0, 'neither': 0}
        for t in tasks:
            x = next(r['passed'] for r in summary if r['task']==t and r['arm']==a)
            y = next(r['passed'] for r in summary if r['task']==t and r['arm']==b)
            outcome['both' if x and y else a if x else b if y else 'neither'] += 1
        rng = random.Random(20261220)
        draws = [contrast(summary, [rng.choice(tasks) for _ in tasks], a, b) for _ in range(10_000)]
        leave = [contrast(summary, [t for t in tasks if t!=drop], a, b) for drop in tasks]
        diff, saving = contrast(summary, tasks, a, b)
        pairs[f'{a}-{b}'] = dict(outcome=outcome, passDiff=round(diff, 4),
                                 tokenSavingPerSuccess=round(saving, 4) if saving is not None else None,
                                 passDiffCI=interval(d for d, _ in draws),
                                 savingCI=interval(s for _, s in draws),
                                 savingUndefinedDraws=sum(s is None for _, s in draws),
                                 leaveOneOutSaving=[round(s, 4) if s is not None else None for _, s in leave])
    return dict(base=experiment.BASE, model=run.MODEL, order=run.ORDER, cap=run.CAP, arms=arms, pairs=pairs)


def export(out):
    check(load(run.W/'manifest.json')['order']==run.ORDER, 'order changed')
    cases = {c['id']: c for c in load(run.DATA/'verification.json')['cases']}
    summary, traces, tools, patches, seen = [], [], [], [], set()
    for name in run.ORDER:
        check((run.W/'live'/name/'receipt.json').exists(), f'Incomplete trial {name}')
        s, t, u, p = trial(name, cases[name[:2]], seen)
        summary.append(s)
        traces.extend(t)
        tools.extend(u)
        patches.extend(p)
    check(sum(s['total'] for s in summary)<=run.CAP, 'over budget')
    out.mkdir()
    save(out/'trials.csv', summary)
    save(out/'requests.csv', traces)
    save(out/'tools.csv', tools)
    (out/'changes.diff').write_text(''.join(patches).replace('\n \n', '\n\n'))
    (out/'summary.json').write_text(json.dumps(summarize(summary), indent=2, ensure_ascii=False)+'\n')
    print(len(summary), 'trials,', len(traces), 'requests,', sum(t['total'] for t in traces), 'tokens')


if __name__=='__main__':
    export(Path(sys.argv[2]))
