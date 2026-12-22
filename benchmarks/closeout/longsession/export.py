"""Offline only. Cross-check the long-session receipts and export per-task and per-request data.

Usage: python3 -B benchmarks/closeout/longsession/export.py RAW_DIR NEW_OUT_DIR
RAW_DIR holds chain/manifest.json and chain-live/<arm>/ as written by chain.py.
"""
from decimal import Decimal
from pathlib import Path
import csv
import json
import sys

RAW = Path(sys.argv[1]).resolve()


def load(path):
    return json.loads(Path(path).read_text(encoding='utf8'))


def save(path, rows):
    with path.open('x', newline='', encoding='utf8') as f:
        writer = csv.DictWriter(f, fieldnames=list(rows[0]), lineterminator='\n')
        writer.writeheader()
        writer.writerows(rows)


def check(ok, why):
    if not ok:
        raise ValueError(why)


def arm_rows(arm, order):
    root = RAW/'chain-live'/arm
    events = [json.loads(line) for line in (root/'agent/events.jsonl').read_text().splitlines()]
    judged = load(root/'judged.json')
    gateway = sorted(load(root/'gateway.json'), key=lambda r: r['t'])
    usage = [e['data'] for e in events if e['event'] == 'usage']
    requests = [e['data'] for e in events if e['event'] == 'request']
    check(len(gateway) == len(usage) == len(requests), f'{arm} request count')
    seen = set()
    traces = []
    for g, q, u in zip(gateway, requests, usage):
        check(q['n'] == u['n'] and g['rid'] not in seen, arm)
        seen.add(g['rid'])
        check(g['status'] == 200 and g['access'] == 'subscription' and g['model'] == 'deepseek-v4.1-flash', arm)
        check((g['cache_write'] or 0) == 0 and g['cache_read'] == u['cached'] and g['in'] + u['cached'] == u['input']
              and g['out'] == u['output'], f'{arm} {u["n"]}')
        traces.append(dict(arm=arm, task=q['task'], request=q['n'], taskRequest=q['t'], estimate=q['estimate'],
                           lineVisible=q['lineVisible'], input=u['input'], cached=u['cached'],
                           uncached=u['input'] - u['cached'], output=u['output'], ms=u['ms'], credits=g['credits']))
    tasks = []
    done = {e['data']['task']: e['data'] for e in events if e['event'] == 'task_done'}
    skipped = {e['data']['task'] for e in events if e['event'] == 'task_skipped'}
    for k in order:
        rows = [t for t in traces if t['task'] == k]
        ctx = [e['data'] for e in events if e['event'] == 'context' and e['data'].get('task') == k]
        tools = [e['data'] for e in events if e['event'] == 'tool' and e['data']['task'] == k]
        edit = next((t['at'] for t in tools if t['name'] == 'edit_file'), None)
        end = done.get(k, {})
        tasks.append(dict(arm=arm, task=k, passed=judged[k]['passed'],
                          failed='|'.join(judged[k]['failed'] + judged[k]['hiddenFailed']),
                          status='SKIPPED' if k in skipped else end.get('status'), reason=end.get('reason'),
                          requests=len(rows),
                          overflows=sum(e['event'] == 'overflow' and e['data']['task'] == k for e in events),
                          collapses=sum(c['trigger'] == 'context_collapse' for c in ctx)
                          + sum(e['event'] == 'sticky' and e['data']['task'] == k and e['data']['added'] > 0 for e in events),
                          snips=sum(c['trigger'] == 'snip' for c in ctx),
                          summaries=sum(bool(c['summarized']) for c in ctx),
                          emergencies=sum(c['trigger'] == 'emergency' for c in ctx),
                          firstEdit=edit,
                          targetReads=sum(t['name'] == 'read_file' and t['target'] and (edit is None or t['at'] < edit)
                                          for t in tools),
                          historyAtEnd=end.get('history'),
                          peakEstimate=max([t['estimate'] for t in rows], default=0),
                          input=sum(t['input'] for t in rows), cached=sum(t['cached'] for t in rows),
                          output=sum(t['output'] for t in rows),
                          credits=sum(Decimal(str(t['credits'])) for t in rows)))
    return tasks, traces


def main(out):
    manifest = load(RAW/'chain/manifest.json')
    order, arms = manifest['order'], manifest['arms']
    tasks, traces = [], []
    for arm in arms:
        t, r = arm_rows(arm, order)
        tasks += t
        traces += r
    summary = {}
    for arm in arms:
        rows = [t for t in tasks if t['arm'] == arm]
        inp = sum(t['input'] for t in rows)
        cached = sum(t['cached'] for t in rows)
        credits = sum(t['credits'] for t in rows)
        passed = sum(t['passed'] for t in rows)
        summary[arm] = dict(passed=passed, requests=sum(t['requests'] for t in rows),
                            overflows=sum(t['overflows'] for t in rows),
                            firstOverflowTask=next((t['task'] for t in rows if t['overflows']), None),
                            collapses=sum(t['collapses'] for t in rows), snips=sum(t['snips'] for t in rows),
                            summaries=sum(t['summaries'] for t in rows), emergencies=sum(t['emergencies'] for t in rows),
                            input=inp, cached=cached, output=sum(t['output'] for t in rows),
                            hitRate=round(cached / inp, 4) if inp else None, credits=str(credits),
                            creditsPerPass=str(round(credits / passed, 2)) if passed else None,
                            skipped=sum(t['status'] == 'SKIPPED' for t in rows))
    out.mkdir()
    save(out/'tasks.csv', tasks)
    save(out/'requests.csv', traces)
    (out/'summary.json').write_text(json.dumps(dict(order=order, arms=arms, window=manifest['window'],
                                                    caps=manifest['caps'], runtime=manifest['runtime'],
                                                    summary=summary), indent=2, ensure_ascii=False) + '\n')
    print(json.dumps(summary, indent=1, ensure_ascii=False))


if __name__ == '__main__':
    main(Path(sys.argv[2]))
