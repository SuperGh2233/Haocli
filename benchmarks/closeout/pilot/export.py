"""Offline only. Cross-check the original receipts and export anonymous per-request data."""
import csv
import difflib
import json
from decimal import Decimal
from pathlib import Path
import sys

from run import W, ORDER, MODEL, DATA, FIX, CAP, check, digest, read_results


def save(path, rows):
    with path.open('x', newline='', encoding='utf8') as f:
        writer = csv.DictWriter(f, fieldnames=list(rows[0]), lineterminator='\n')
        writer.writeheader()
        writer.writerows(rows)


def load(path):
    return json.loads(path.read_text(encoding='utf8'))


def export(out):
    cases = {c['id']:c for c in load(DATA/'verification.json')['cases']}
    summary, traces, tools, patches, seen = [], [], [], [], set()
    for name in ORDER:
        root = W/'live'/name
        check((root/'receipt.json').exists(), f'Incomplete trial {name}')
        case = cases[name[:2]]
        data = load(root/'receipt.json')
        events = [json.loads(line) for line in (root/'agent/events.jsonl').read_text().splitlines()]
        def rows(key):
            return [e['data'] for e in events if e['event']==key]

        end, = rows('done')
        check(not rows('invalid') and not rows('missing_usage') and not rows('unresolved'), name)
        gateway = sorted(load(root/'gateway.json'), key=lambda r:r['t'])
        check(len(gateway)==len(rows('usage'))==len(rows('request'))==data['requests'], name)
        results = {t['id']:t for t in rows('result')}
        check(len(results)==len(rows('tool'))==len(rows('result')), name)
        for action in rows('tool'):
            item = results.pop(action['id'])
            check(item['name']==action['name'], name)
            tools.append(dict(trial=name, request=action['at'], tool=action['name'], target=action['target'],
                              offset=action['offset'], limit=action['limit'], status=item['status'],
                              returnedLine=item['containsOriginal']))

        pending, effects = [], {}
        for e in events:
            if e['event']=='context':
                c = e['data']
                check(c['trigger']=='context_collapse', 'Review new compression type')
                pending.append(c)
            if e['event']=='request':
                check(len(pending)<=1, 'Review multiple context events')
                effects[e['data']['n']] = pending[0] if pending else {}
                pending = []
        for n,(g,q,u) in enumerate(zip(gateway, rows('request'), rows('usage')),1):
            check(n==q['n']==u['n'] and g['rid'] and g['rid'] not in seen, name)
            seen.add(g['rid'])
            check(g['req']==MODEL and g['model']==MODEL.split('/')[1]
                  and g['access']=='subscription' and g['status']==200, name)
            check(g['cache_write']==0 and g['cache_read']==u['cached']
                  and g['in']+u['cached']==u['input'] and g['out']==u['output'], f'{name} {n}')
            effect=effects[n]
            traces.append(dict(trial=name, request=n, ref=digest(g['rid'].encode())[:16], kind=q['kind'],
                               original=q['originalReadVisible'], line=q['lineInTools'], context=effect.get('trigger'),
                               before=effect.get('beforeTokens'), after=effect.get('afterTokens'),
                               replaced=effect.get('clearedToolResults'),
                               estimate=q['estimate'], input=u['input'], cached=u['cached'], uncached=g['in'],
                               output=u['output'], total=u['input']+u['output'], ms=u['ms'], credits=g['credits']))

        target=case['allowed']
        src=root/'agent/project'/target
        check(digest(src.read_bytes())==data['target']==digest((root/'judge'/target).read_bytes()), name)
        patches.extend(difflib.unified_diff((FIX/name[:2]/'project'/target).read_text().splitlines(True),
                                            src.read_text().splitlines(True), 'a/'+name+'/'+target, 'b/'+name+'/'+target))
        failed=read_results(root/'judge',case['suite'],case['originalTests'])
        hidden=read_results(root/'judge','CloseoutHiddenTest',2)
        check(failed==data['failed'] and hidden==data['hiddenFailed']
              and data['passed']==(not failed and not hidden),name)
        calls=[r for r in traces if r['trial']==name]
        totals={k:sum(r[k] for r in calls) for k in ('input','cached','uncached','output','total')}
        check(totals['total']==end['total']==data['tokens'], name)
        edit=next((r['at'] for r in rows('tool') if r['name']=='edit_file'),None)
        reads=[t for t in tools if t['trial']==name and t['tool']=='read_file' and t['target']
               and t['status']=='SUCCESS' and (not edit or t['request']<edit)]
        summary.append(dict(trial=name, passed=data['passed'], originalPassed=case['originalTests']-len(failed),
                            hiddenPassed=2-len(hidden), failed='|'.join(failed+hidden),
                            status=end['status'], reason=end['reason'], requests=len(calls),
                            firstInput=calls[0]['input'], firstLine=calls[0]['line'],
                            firstEdit=edit, lineAtEdit=calls[edit-1]['line'] if edit else None,
                            readsBeforeEdit=len(reads), lineReads=sum(t['returnedLine'] for t in reads),
                            collapses=sum(c['trigger']=='context_collapse' for c in rows('context')),
                            summaries=sum(c['summarized'] for c in rows('context')),
                            ms=events[-1]['time']-events[0]['time'], **totals,
                            credits=sum(Decimal(str(r['credits'])) for r in calls), sha256=data['target']))
    check(summary and sum(s['total'] for s in summary)<=CAP,'empty or over budget')
    out.mkdir()
    save(out/'trials.csv',summary)
    save(out/'requests.csv',traces)
    save(out/'tools.csv',tools)
    (out/'changes.diff').write_text(''.join(patches).replace('\n \n','\n\n'))
    print(len(summary),'trials,',len(traces),'requests,',sum(t['total'] for t in traces),'tokens')


if __name__=='__main__':
    export(Path(sys.argv[2]))
