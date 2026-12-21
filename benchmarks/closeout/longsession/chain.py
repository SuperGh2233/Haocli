"""Long-session experiment: one conversation fixes twelve defects in a row under a simulated window.

Usage (from the repository root, W is a /private/tmp/haocli-chain.* directory with base/ and isolated/):
  python3 -B benchmarks/closeout/longsession/chain.py W build
  python3 -B benchmarks/closeout/longsession/chain.py W run ARM dry|live
  python3 -B benchmarks/closeout/longsession/chain.py W judge ARM
The model is only called by `run ARM live`; every other action is offline.
"""
from pathlib import Path
import difflib
import json
import random
import shutil
import sys
import time

sys.path.insert(0, str(Path(__file__).resolve().parents[1]/'pilot'))
import run  # noqa: E402  (reads W from argv[1])
from grade import check, files, digest, read_results, write_json, PREFIX  # noqa: E402

W = run.W
FIX = run.FIX
DATA = run.DATA
CHAIN = W/'chain'
WINDOW = 256_000
CAPS = {'A': 80.0, 'B': 100.0, 'C': 120.0, 'D': 60.0}   # estimated points per arm
TOKEN_CAP = 60_000_000                         # tokens per arm
SEED = 20261220


def load(path):
    return json.loads(Path(path).read_text(encoding='utf8'))


def order():
    # Same task order as the paired runs: the first shuffle of the shared seed.
    tasks = list(range(1, 13))
    random.Random(SEED).shuffle(tasks)
    return [f'{t:02}' for t in tasks]


def arm_order():
    arms = list('ABC')
    random.Random(SEED + 1).shuffle(arms)
    return arms


def cases():
    return {c['id']: c for c in load(DATA/'verification.json')['cases']}


def build():
    check(not CHAIN.exists(), 'chain already built')
    spec, ids = cases(), order()
    inputs = {c['id']: c for c in load(FIX/'inputs.json')}
    project = CHAIN/'project'
    shutil.copytree(FIX/ids[0]/'project', project)
    for k in ids:
        shutil.copyfile(FIX/k/'project'/spec[k]['allowed'], project/spec[k]['allowed'])
    # Every other file is identical across the single-defect fixtures.
    for k in ids:
        other = files(FIX/k/'project')
        for path, value in other.items():
            if path != spec[k]['allowed'] and path not in {spec[j]['allowed'] for j in ids}:
                check(files(project).get(path) == value, f'fixture {k} differs at {path}')
        break
    # Line replacements that turn a correct copy of each target into its defective copy.
    fixes = {}
    for j in ids:
        donor = next(k for k in ids if k != j)
        good = (FIX/donor/'project'/spec[j]['allowed']).read_text(encoding='utf8').splitlines()
        bad = (FIX/j/'project'/spec[j]['allowed']).read_text(encoding='utf8').splitlines()
        pairs = []
        for tag, i1, i2, j1, j2 in difflib.SequenceMatcher(None, good, bad).get_opcodes():
            if tag == 'equal':
                continue
            check(tag == 'replace' and i2 - i1 == j2 - j1, f'defect {j} changes line count')
            pairs += [(f'{i + 1:5d} | {good[i]}', f'{i + 1:5d} | {bad[j1 + i - i1]}') for i in range(i1, i2)]
        fixes[j] = pairs
    prefixes = {k: load(FIX/k/'prefix.json') for k in ids}
    systems = {json.dumps(p[0], sort_keys=True) for p in prefixes.values()}
    check(len(systems) == 1, 'system prompts differ')
    tasks, leaks = [], []
    for k in ids:
        target = spec[k]['allowed']
        messages = []
        reads = {}
        for m in prefixes[k][1:]:
            m = json.loads(json.dumps(m))
            for call in m.get('toolCalls') or []:
                reads[call['id']] = json.loads(call['function']['arguments']).get('path', '').lstrip('./')
                call['id'] = f't{k}-' + call['id']
            if m.get('toolCallId'):
                path = reads[m['toolCallId']]
                m['toolCallId'] = f't{k}-' + m['toolCallId']
                for j in ids:
                    if j != k and path == spec[j]['allowed']:
                        for old, new in fixes[j]:
                            if old in m['content']:
                                m['content'] = m['content'].replace(old, new)
                                leaks.append(dict(task=k, other=j, line=old.split('|')[0].strip()))
            messages.append(m)
        check(messages[-1]['role'] == 'user', 'prefix must end with the continuation')
        line = inputs[k]['evidenceLine']
        original = (project/target).read_text(encoding='utf8').splitlines()[line - 1]
        check(original.strip() == inputs[k]['evidenceText'].strip(), f'defect line {k}')
        tasks.append(dict(id=k, target=target, line=line, original=original, messages=messages))
        hidden = (FIX/k/'grader/CloseoutHiddenTest.java').read_text(encoding='utf8')
        check(hidden.count('class CloseoutHiddenTest') == 1, f'hidden test {k}')
        (CHAIN/'hidden').mkdir(parents=True, exist_ok=True)
        (CHAIN/'hidden'/f'CloseoutHidden{k}Test.java').write_text(
            hidden.replace('class CloseoutHiddenTest', f'class CloseoutHidden{k}Test'), encoding='utf8')
    write_json(CHAIN/'chain.json', dict(system=prefixes[ids[0]][0], tasks=tasks))
    manifest = dict(order=ids, arms=arm_order(), window=WINDOW, caps=CAPS, tokenCap=TOKEN_CAP, seed=SEED,
                    model=run.MODEL, runtime=digest((run.BIN/'hao.jar').read_bytes()), leaks=leaks,
                    project=digest(json.dumps(files(project), sort_keys=True).encode()),
                    chain=digest((CHAIN/'chain.json').read_bytes()),
                    code={p.name: digest(p.read_bytes()) for p in
                          [Path(__file__).resolve(), run.HERE/'longsession/Chain.java',
                           run.HERE/'longsession/ChainRegistry.java', run.HERE/'OldestFirst.java',
                           run.HERE/'pilot/run.py']})
    write_json(CHAIN/'manifest.json', manifest)
    print('order', ids, 'arms', manifest['arms'], 'leak lines fixed', len(leaks))


def gateway_rows():
    rows = run.get('magpie/usage/requests?limit=3000&provider=workbuddy')['rows']
    keys = ('rid', 't', 'req', 'model', 'status', 'in', 'out', 'cache_read', 'cache_write', 'access', 'credits', 'ms')
    return [{k: r.get(k) for k in keys} for r in rows if r.get('req') == run.MODEL]


def run_arm(arm, mode):
    live = mode == 'live'
    check(arm in 'ABCD' and mode in ('dry', 'live'), 'arm or mode')
    manifest = load(CHAIN/'manifest.json')
    check(manifest['chain'] == digest((CHAIN/'chain.json').read_bytes()), 'chain changed')
    if live:
        check((W/'chain-dry'/arm/'checked.json').exists(), 'dry run required')
        arms = manifest['arms']
        for earlier in arms[:arms.index(arm)]:
            check((W/'chain-live'/earlier/'judged.json').exists(), 'previous arm not judged')
        check(any(m['id'] == run.MODEL for m in run.get('models')['data']), 'model')
        seen = {r['rid'] for r in gateway_rows()}
    root = W/('chain-live' if live else 'chain-dry')/arm
    root.mkdir(parents=True)  # never resume or overwrite a session
    agent = root/'agent'
    agent.mkdir()
    shutil.copytree(CHAIN/'project', agent/'project')
    shutil.copyfile(CHAIN/'chain.json', agent/'chain.json')
    if live:
        write_json(root/'prior.json', sorted(seen))
    args = [str(run.BIN/'jdk/bin/java'), '-Dhaocli.llm.retry.max-attempts=1',
            '-Dhaocli.llm.call.timeout.seconds=600', f'-Dhaocli.context.budget.tokens={WINDOW}',
            '-Dhaocli.tools.defer=off', '-Dhaocli.memory.nested=false', '-Djava.net.preferIPv4Stack=true',
            '-Djava.net.useSystemProxies=false', '-cp', f'{run.BIN}/classes:{run.BIN}/hao.jar',
            'com.haocli.agent.Chain', arm, mode, str(WINDOW), str(CAPS[arm]), str(TOKEN_CAP)]
    code = run.sandbox(agent, live, args, root/'agent.log', 4 * 3600)
    events = [json.loads(line) for line in (agent/'events.jsonl').read_text().splitlines()]
    usage = [e['data'] for e in events if e['event'] == 'usage']
    done = [e['data'] for e in events if e['event'] == 'done']
    tokens = sum(u['input'] + u['output'] for u in usage)
    print(arm, mode, 'exit', code, 'requests', len(usage), 'tokens', tokens, flush=True)
    check(code == 0 and done and done[0]['total'] == tokens, 'session incomplete')
    if live:
        for _ in range(15):
            new = [r for r in gateway_rows() if r['rid'] not in seen]
            ours, foreign = run.match(new, usage)
            if ours is not None:
                break
            time.sleep(2)
        write_json(root/'gateway.json', ours if ours is not None else new)
        if foreign:
            write_json(root/'gateway-foreign.json', foreign)
        check(ours is not None and all(r['status'] == 200 and r['access'] == 'subscription'
                                       and r['model'] == 'deepseek-v4.1-flash' for r in ours), 'review gateway records')
    spec = cases()
    original = files(CHAIN/'project')
    after = {k: v for k, v in files(agent/'project').items() if not k.startswith('.haocli/tool-outputs/')}
    targets = {spec[k]['allowed'] for k in manifest['order']}
    check(set(original) == set(after) and all(original[p] == after[p] for p in original if p not in targets),
          'edits outside the twelve targets')
    write_json(root/'checked.json', dict(arm=arm, mode=mode, tokens=tokens, requests=len(usage),
                                         changed=sorted(p for p in targets if original[p] != after[p])))
    if not live:
        overflow = sum(e['event'] == 'overflow' for e in events)
        finished = [e['data'] for e in events if e['event'] == 'task_done']
        print(' tasks', len(finished), 'overflows', overflow,
              'history', [f['history'] for f in finished])


def judge(arm):
    spec, manifest = cases(), load(CHAIN/'manifest.json')
    root = W/'chain-live'/arm
    check((root/'checked.json').exists() and not (root/'judged.json').exists(), 'not ready to judge')
    results = {}
    for k in manifest['order']:
        folder = root/'judge'/k
        folder.mkdir(parents=True)
        (folder/'.mvn').mkdir()
        shutil.copyfile(W/'base/pom.xml', folder/'pom.xml')
        shutil.copytree(W/'base/src', folder/'src')
        shutil.copyfile(root/'agent/project'/spec[k]['allowed'], folder/spec[k]['allowed'])
        package = spec[k]['allowed'].split('/')[-2]
        hidden = f'CloseoutHidden{k}Test'
        shutil.copyfile(CHAIN/'hidden'/f'{hidden}.java', folder/PREFIX/package/f'{hidden}.java')
        args = [str(run.BIN/'maven/bin/mvn'), '-o', '-Daether.syncContext.named.factory=rwlock-local',
                '-Daether.syncContext.named.nameMapper=gav', '-Dmaven.repo.local=' + str(run.BIN/'repository'),
                'clean', 'test', '-DskipTests=false', '-Dtest=' + spec[k]['suite'] + ',' + hidden]
        rc = run.sandbox(folder, False, args, root/'judge'/f'{k}.log', 300)
        fails = read_results(folder, spec[k]['suite'], spec[k]['originalTests'])
        hidden_fails = read_results(folder, hidden, 2)
        check((rc == 0) == (not fails and not hidden_fails), f'inconsistent judge {k}')
        results[k] = dict(passed=rc == 0, failed=fails, hiddenFailed=hidden_fails)
        print(arm, k, 'passed', rc == 0, flush=True)
    write_json(root/'judged.json', results)


if __name__ == '__main__':
    action = sys.argv[2]
    if action == 'build':
        build()
    elif action == 'run':
        run_arm(sys.argv[3], sys.argv[4])
    elif action == 'judge':
        judge(sys.argv[3])
    else:
        raise ValueError(action)
