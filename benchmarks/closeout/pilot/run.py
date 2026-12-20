"""Mac-only, local magpie. Defaults to P1/P2. Never retry a started trial."""
from pathlib import Path
import csv
import http.client
import json
import os
import shutil
import subprocess
import sys
import time

sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
from grade import check, check_scope, files, tree_id, digest, read_results, PREFIX, HERE, write_json

ORDER = ['P1-B','P1-C','P1-A','P2-C','P2-A','P2-B']
MODEL = 'workbuddy/deepseek-v4.1-flash'
FIX = HERE/'artifacts/offline-20261220'
DATA = HERE.parents[1]/'docs/evals/results/2026-12-20-closeout'
W = Path(sys.argv[1]).resolve()
BIN = W/'isolated'
CAP = 2_000_000


def get(path):
    con = http.client.HTTPConnection('127.0.0.1',3425,timeout=10)
    con.request('GET','/v1/'+path)
    res = con.getresponse()
    check(res.status==200,'gateway unavailable')
    return json.loads(res.read())


def requests():
    rows = get('magpie/usage/requests?limit=300&provider=workbuddy')['rows']
    return [{k:r.get(k) for k in ('rid','t','req','model','status','in','out','cache_read','cache_write',
                                   'access','credits','ms')} for r in rows if r.get('req')==MODEL]


def match(rows, usage):
    """Pair each local request with one gateway row by (input incl. cache, output).

    Other clients may use the same gateway model at the same time; their rows are returned separately.
    Returns (ours, foreign), or (None, rows) if some local request has no row or a pair is ambiguous."""
    def key(r):
        return (r['in']+(r['cache_read'] or 0)+(r['cache_write'] or 0), r['out'])
    pool=sorted(rows, key=lambda r: r['t'])
    ours=[]
    for want in [(u['input'], u['output']) for u in usage]:
        hits=[r for r in pool if key(r)==want]
        if not hits: return None, rows
        ours.append(hits[0]); pool.remove(hits[0])
    if any(key(r) in {(u['input'], u['output']) for u in usage} for r in pool): return None, rows
    return ours, pool


def sandbox(folder, online, args, log, timeout):
    # Private JDK and Maven cache, no access to the user's home. Model and judge never share a process.
    (folder/'tmp').mkdir()
    (folder/'home').mkdir()
    policy = folder.parent/(folder.name+'.sb')
    policy.write_text(f'''(version 1)
(allow default)
(deny network*)
(deny file-read* (subpath "/Users") (subpath "/Volumes") (subpath "/private/tmp") (subpath "/private/var/folders"))
(deny file-write*)
(allow file-read* (subpath "{BIN}"))
(allow file-read* file-write* (subpath "{folder}") (literal "/dev/null") (literal "/dev/random") (literal "/dev/urandom"))
(allow file-read-metadata)
''' + ('(allow network-outbound (remote ip "localhost:3425"))\n' if online else ''))
    java = BIN/'jdk'
    env = dict(HOME=str(folder/'home'),TMPDIR=str(folder/'tmp'),JAVA_HOME=str(java),
               PATH=f'{java}/bin:/usr/bin:/bin',MAVEN_BASEDIR=str(folder),LANG='en_US.UTF-8',
               JAVA_TOOL_OPTIONS=f'-Duser.home={folder}/home -Djava.io.tmpdir={folder}/tmp -XX:-UsePerfData')
    with log.open('w') as f:
        return subprocess.run(['/usr/bin/sandbox-exec','-f',str(policy),*args],env=env,cwd=folder,
                              stdout=f,stderr=subprocess.STDOUT,timeout=timeout).returncode


def trial(name, live, *, line=None, resume=False):
    formal = line is not None
    prefix = '/private/tmp/haocli-formal.' if formal else '/private/tmp/haocli-pilot.'
    check(name in ORDER and str(W).startswith(prefix),'bad trial or working directory')
    key,arm=name.split('-')
    # 新运行时改了 C 组的投影，上一轮离线重放的首次请求大小和初始可见性不再适用：只记录，不比对
    free = formal and arm=='C' and os.environ.get('HAOCLI_CLOSEOUT_FREE_C')=='1'
    root=W/('live' if live else 'dry')
    root.mkdir(exist_ok=True)
    used=0
    for earlier in ORDER[:ORDER.index(name)]:
        result=json.loads((root/earlier/'receipt.json').read_text())
        used+=result['tokens']
    check(used+350000<=CAP,'insufficient remaining reserve')
    spec=next(c for c in json.loads((DATA/'verification.json').read_text())['cases'] if c['id']==key)
    frozen=FIX/key
    check(tree_id(files(frozen/'project'))==spec['start'],'project changed')
    check(digest((frozen/'prefix.json').read_bytes())==spec['prefix'],'prefix changed')
    check(digest((frozen/'grader/CloseoutHiddenTest.java').read_bytes())==spec['hidden'],'tests changed')
    with (DATA/'replay.csv').open() as f:
        first=next(r for r in csv.DictReader(f) if r['id']==key and r['arm']==arm
                   and r['order']=='original' and r['window']=='32000')
    if live:
        check((W/'dry'/name/'receipt.json').exists(),'dry run required')
        check(any(m['id']==MODEL and m['max_output_tokens']<=128000 for m in get('models')['data']),'model')
        seen={r['rid'] for r in requests()}
    run=root/name
    agent=run/'agent'
    project=agent/'project'
    if resume:
        # Accounting only: the model is never called again for a trial that already ran.
        check(live and run.exists() and not (run/'checked.json').exists(),'nothing to recheck')
        seen=set(json.loads((run/'prior.json').read_text()))
    else:
        run.mkdir()  # do not resume or overwrite a trial
        shutil.copytree(frozen/'project',project)
        shutil.copyfile(frozen/'prefix.json',agent/'prefix.json')
    args=[str(BIN/'jdk/bin/java'),'-Dhaocli.llm.retry.max-attempts=1','-Dhaocli.llm.call.timeout.seconds=240',
          '-Dhaocli.context.budget.tokens=32000','-Dhaocli.tools.defer=off','-Dhaocli.memory.nested=false',
          '-Djava.net.preferIPv4Stack=true','-Djava.net.useSystemProxies=false','-cp',f'{BIN}/classes:{BIN}/hao.jar','com.haocli.agent.Formal' if formal else 'com.haocli.agent.Pilot',
          arm,spec['allowed'],str(line) if formal else '265' if key=='P1' else '107','pilot' if live else 'dry',str(CAP-used),'-1' if free else first['sent']]
    if live and not resume:
        write_json(run/'prior.json',sorted(seen))
    code=0 if resume else sandbox(agent,live,args,run/'agent.log',920)
    events=[json.loads(line) for line in (agent/'events.jsonl').read_text().splitlines()]
    def values(tag):
        return [e['data'] for e in events if e['event']==tag]
    usage=values('usage')
    n=len(usage)
    tokens=sum(u['input']+u['output'] for u in usage)
    print(name,'agent',code,'requests',n,'tokens',tokens,'total',used+tokens,flush=True)
    check(code==0 and n and n==len(values('request')) and values('done')[0]['total']==tokens,'agent or usage incomplete')
    initial=values('visible')[0]['original'] if formal else values('request')[0]['originalReadVisible']
    check(free or initial==(first['defectLine']=='True'),'visibility mismatch')
    check(tokens+used<=CAP,'total cap')
    if live:
        for _ in range(8):
            new=[r for r in requests() if r['rid'] not in seen]
            ours,foreign=match(new,usage)
            if ours is not None: break
            time.sleep(1)
        write_json(run/'gateway.json',ours if ours is not None else new)
        if foreign: write_json(run/'gateway-foreign.json',foreign)
        check(ours is not None and all(r['status']==200 and r['access']=='subscription' and
                                       r['model']=='deepseek-v4.1-flash' for r in ours),'review gateway records')
    original=files(frozen/'project')
    after=files(project)
    # Isolate only tool output data created by the runtime. Model has no permission to edit it.
    check_scope(original,{k:v for k,v in after.items() if not k.startswith('.haocli/tool-outputs/')},spec['allowed'])
    write_json(run/'checked.json',dict(name=name,tokens=tokens,requests=n,changed=original!=after,
                                     target=digest((project/spec['allowed']).read_bytes())))
    if not live:
        if formal: check(values('evidence')[0]['hit'],'dry marker')
        check(n==2 and values('result')[0]['success'] and values('result')[0]['containsOriginal'],'dry read')
        shutil.copyfile(run/'checked.json',run/'receipt.json')


def judge(name):
    check(name in ORDER,'trial')
    run=W/'live'/name
    info=json.loads((run/'checked.json').read_text())
    spec=next(c for c in json.loads((DATA/'verification.json').read_text())['cases'] if c['id']==name[:2])
    src=run/'agent/project'/spec['allowed']
    check(digest(src.read_bytes())==info['target'],'candidate changed')
    folder=run/'judge'
    folder.mkdir()
    (folder/'.mvn').mkdir()
    shutil.copyfile(W/'base/pom.xml',folder/'pom.xml')
    shutil.copytree(W/'base/src',folder/'src')
    shutil.copyfile(src,folder/spec['allowed'])
    package=spec['allowed'].split('/')[-2]
    shutil.copyfile(FIX/name[:2]/'grader/CloseoutHiddenTest.java',folder/PREFIX/package/'CloseoutHiddenTest.java')
    args=[str(BIN/'maven/bin/mvn'),'-o','-Daether.syncContext.named.factory=rwlock-local',
          '-Daether.syncContext.named.nameMapper=gav','-Dmaven.repo.local='+str(BIN/'repository'),
          'clean','test','-DskipTests=false','-Dtest='+spec['suite']+',CloseoutHiddenTest']
    rc=sandbox(folder,False,args,run/'judge.log',180)
    fails=read_results(folder,spec['suite'],spec['originalTests'])
    hidden=read_results(folder,'CloseoutHiddenTest',2)
    check((rc==0)==(not fails and not hidden),'inconsistent judge')
    info.update(passed=rc==0,failed=fails,hiddenFailed=hidden)
    write_json(run/'receipt.json',info)
    print(name,'passed',info['passed'],'failed',fails,hidden)


if __name__=='__main__':
    if sys.argv[2]=='dry':
        for label in ORDER:
            trial(label,False)
    elif sys.argv[2]=='pilot':
        trial(sys.argv[3],True)
    elif sys.argv[2]=='judge':
        judge(sys.argv[3])
    else:
        raise ValueError('dry | pilot NAME | judge NAME')
