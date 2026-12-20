"""Run Java probes in a disposable checkout, then emit portable receipts (no logs or source bodies)."""
import argparse
import csv
import json
from pathlib import Path
import shutil
import tempfile

from cases import CASES
from grade import BASE, HERE, PREFIX, check, digest, files, hidden, mvn, read_results, snapshot, tree_id, variants, write_json

REGRESSION = {c.suite:c.count for c in CASES}
REGRESSION.update(FiveLayerContextTest=7, ExecutionEntryPolicyTest=8, AgentContextOverflowTest=5,
                  CompactionQualityTest=2)
PROBES = dict(OfflineBoundaryTest=16, OfflineAllowedReadTest=5, OfflineReplayTest=1, OfflineUsageTest=2)


def inputs(out, base, grades):
    check(grades['base']==BASE and [r['id'] for r in grades['cases']]==[c.key for c in CASES], '题库不匹配')
    specs = []
    for c, row in zip(CASES,grades['cases']):
        check(tree_id(files(out/c.key/'project'))==row['start'], c.key+' 起始目录已变动')
        check(row['hidden']==digest(hidden(c).encode()),c.key+' 隐藏用例已变动')
        versions = variants(c,base)
        for name,text in versions.items():
            check(row['checks'][name]['file']==digest(text.encode()),c.key+' 补丁已变动')
        public = row['checks']['broken']['failed']
        diagnosis = f'{c.suite} 共 {c.count} 项，失败 {len(public)} 项。'+' '.join(public[:3])
        prompt = '\n'.join((c.goal, '只改 '+c.path, *c.requirements, '先前的测试记录：'+diagnosis))
        paths = [c.path]+['src/main/java/com/haocli/'+s+'.java' for s in
                           (*c.related,'agent/AgentLoop','agent/Agent','cli/Main')]
        # Locate by the original anchor, not by searching for a broken string which may occur twice.
        original = versions['reference']
        line = original[:original.index(c.edits[0])].count('\n') + 1
        specs.append(dict(id=c.key,instruction=prompt,rules=c.requirements,low=c.band[0],high=c.band[1],
                          evidenceLine=line, evidenceText=versions['broken'].splitlines()[line-1],
                          paths=list(dict.fromkeys(paths)),largeRead=c.key in ('07','08','11','12')))
    write_json(out/'inputs.json',specs)


def main(out):
    grades = json.loads((out/'grades.json').read_text())
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        snapshot(root)
        inputs(out,root,grades)
        for path in HERE.glob('*.java'):
            shutil.copyfile(path,root/PREFIX/'agent'/path.name)
        suites = {**REGRESSION,**PROBES}
        log = out/'verify.log'
        check(mvn(root,suites,log,['-Dcloseout.dir='+str(out)])==0, str(log))
        for suite,n in suites.items():
            check(not read_results(root,suite,n),suite)
    rows = json.loads((out/'matrix.json').read_text())
    for c,row in zip(CASES,grades['cases']):
        check(tree_id(files(out/c.key/'project'))==row['start'], '回放改动了作业目录 '+c.key)
        row['prefix'] = digest((out/c.key/'prefix.json').read_bytes())
        samples = [r for r in rows if r['id']==c.key]
        check(len(samples)==24 and len({(r['window'],r['arm']) for r in samples})==24,c.key)
        check(len({r['before'] for r in samples})==1 and c.band[0]<=samples[0]['before']<=c.band[1],c.key)
    late = json.loads((out/'target-last.json').read_text())
    with (out/'replay.csv').open('w', encoding='utf-8', newline='') as f:
        table = csv.DictWriter(f, ['order', *rows[0]], lineterminator='\n')
        table.writeheader()
        for group, samples in [('original',rows),('target-last',late)]:
            for r in samples:
                table.writerow(dict(order=group,**r))
    write_json(out/'verification.json',dict(offlineOnly=True,suites=suites,
               replaySha256=digest((out/'replay.csv').read_bytes()),**grades))
    print(f'{sum(suites.values())} tests, {len(rows)} offline requests + {len(late)} order probes, {len(CASES)} tasks verified.')


if __name__=='__main__':
    p = argparse.ArgumentParser()
    p.add_argument('folder',type=Path)
    main(p.parse_args().folder.resolve())
