"""One fixed 36-trial series. Each live directory is exclusive, even on failure."""
import itertools
import json
import os
from pathlib import Path
import random
import sys

sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'pilot'))
import run
from grade import check, write_json, digest, BASE

rng=random.Random(20261220)
tasks=list(range(1,13))
arms=[''.join(p) for p in itertools.permutations('ABC')]*2
rng.shuffle(tasks)
rng.shuffle(arms)
run.ORDER=[f'{task:02}-{arm}' for task,seq in zip(tasks,arms) for arm in seq]
run.CAP=int(os.environ.get("HAOCLI_CLOSEOUT_CAP","15000000"))
W=run.W
lines={s['id']:s['evidenceLine'] for s in json.loads((run.FIX/'inputs.json').read_text())}

def manifest():
    paths=[run.DATA/'verification.json',run.DATA/'replay.csv',run.FIX/'inputs.json',
           run.HERE/'OldestFirst.java',run.HERE/'pilot/run.py',run.HERE/'pilot/Pilot.java',
           run.HERE/'pilot/PilotRegistry.java',Path(__file__).resolve(),run.HERE/'formal/Formal.java']
    return dict(base=BASE,seed=20261220,order=run.ORDER,cap=run.CAP,model=run.MODEL,
                freeC=os.environ.get('HAOCLI_CLOSEOUT_FREE_C')=='1',
                runtime=digest((run.BIN/'hao.jar').read_bytes()),
                files={p.name:digest(p.read_bytes()) for p in paths})

def main(action):
    if action=='dry':
        write_json(W/'manifest.json',manifest())
        for name in run.ORDER:
            run.trial(name,False,line=lines[name[:2]])
        return
    check(json.loads((W/'manifest.json').read_text())==manifest(),'manifest changed')
    check(all((W/'dry'/n/'receipt.json').exists() for n in run.ORDER),'incomplete dry run')
    name=sys.argv[3]
    check(name in run.ORDER,'trial')
    if action=='start':
        run.trial(name,True,line=lines[name[:2]])
    elif action=='recheck':
        run.trial(name,True,line=lines[name[:2]],resume=True)
    elif action=='judge':
        run.judge(name)
    else:
        raise ValueError(action)

if __name__=='__main__':
    main(sys.argv[2])
