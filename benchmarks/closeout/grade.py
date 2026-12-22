"""Offline only. Compile only the three trusted fixture variants, never arbitrary submitted code."""
import concurrent.futures
import difflib
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

from cases import CASES

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
# Identity recorded in the frozen results. The 2026-12-22 history rewrite made this commit unreachable.
BASE = '841d3c284f75a9e0098aae6f676317eb8aad1121'
# The same commit after the rewrite: pom.xml and src/main are identical, three test files differ in sample text.
SOURCE = '8688c811d48f7d37cbd2e09691cec8bda8d14887'
PREFIX = 'src/test/java/com/haocli/'


def check(ok, why):
    if not ok:
        raise ValueError(why)


def write_json(path, obj):
    path.write_text(json.dumps(obj, indent=2, ensure_ascii=False) + '\n', encoding='utf8')


def snapshot(where):
    # No local .env, settings, credentials, model caches, build output or project history.
    archive = subprocess.check_output(['git', 'archive', SOURCE, 'pom.xml', 'src'], cwd=ROOT)
    subprocess.run(['tar', 'xf', '-', '-C', str(where)], input=archive, check=True)


def mvn(where, tests, log, extra=()):
    home = os.environ['JAVA_HOME']
    env = {k: os.environ[k] for k in ('HOME','TMPDIR','LANG') if k in os.environ}
    env.update(JAVA_HOME=home, PATH=home+'/bin:'+os.environ['PATH'], LC_ALL='en_US.UTF-8')
    args = ['mvn','-o','clean','test','-DskipTests=false','-Dtest='+','.join(tests), *extra]
    with log.open('w') as f:
        return subprocess.run(args, cwd=where, env=env, stdout=f,
                              stderr=subprocess.STDOUT, timeout=240).returncode


def digest(b):
    return hashlib.sha256(b).hexdigest()


def files(root):
    result = {}
    for f in sorted(root.rglob('*')):
        check(not f.is_symlink(), f'链接不允许出现在作业中 {f}')
        if not f.is_dir():
            check(f.is_file(), f'非法文件 {f}')
            result[f.relative_to(root).as_posix()] = digest(f.read_bytes())
    return result


def tree_id(index):
    return digest(json.dumps(index, sort_keys=True).encode())


def check_scope(original, result, allowed):
    changed = {p for p in original.keys() | result.keys() if original.get(p) != result.get(p)}
    check(changed <= {allowed} and allowed in result, f'越界改动 {changed}')


def hidden(case):
    return """package com.haocli.%s;
import com.haocli.llm.LlmClient.Message;
import java.nio.file.Files;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.haocli.testing.ScriptedLlmClient.call;

class CloseoutHiddenTest {
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir;

    @Test void requirementOne() throws Exception {
        %s
    }

    @Test void requirementTwo() throws Exception {
        %s
    }
}
""" % (case.unit.split('/')[0], *case.checks)


def variants(case, base):
    original = (base/case.path).read_text()
    correct, broken, partial = case.edits
    check(original.count(correct) == 1, f'{case.key} 锚点不唯一')
    return {'broken': original.replace(correct,broken),
            'partial': original.replace(correct,partial), 'reference': original}


def patch(case, start, final):
    return ''.join(difflib.unified_diff(start.splitlines(True),final.splitlines(True),
                                        'a/'+case.path,'b/'+case.path))


def read_results(where, suite, count):
    paths = list((where/'target/surefire-reports').glob('TEST-*.'+suite+'.xml'))
    check(len(paths)==1, f'缺少唯一报告 {suite}')
    root = ET.parse(paths[0]).getroot()
    rows = root.findall('testcase')
    check(len(rows)==int(root.attrib['tests'])==count and count > 0, f'数量异常 {suite}')
    check(int(root.attrib['skipped'])==int(root.attrib['errors'])==0, f'有跳过或错误 {suite}')
    failures = []
    for row in rows:
        check(row.find('error') is None and row.find('skipped') is None, row.attrib['name'])
        if row.find('failure') is not None:
            failures.append(row.attrib['name'])
    check(len(failures)==int(root.attrib['failures']), suite)
    return failures


def materialize(case, base, dest):
    work = dest/'project'
    work.mkdir(parents=True)
    shutil.copyfile(base/'pom.xml',work/'pom.xml')
    shutil.copytree(base/'src/main',work/'src/main')
    texts = variants(case,base)
    (work/case.path).write_text(texts['broken'])
    index = files(work)
    private = dest/'grader'
    private.mkdir()
    (private/'CloseoutHiddenTest.java').write_text(hidden(case))
    for kind in ('reference','partial'):
        (private/(kind+'.patch')).write_text(patch(case,texts['broken'],texts[kind]))
    write_json(private/'files.json',index)
    return work, index


def grade(case, base, dest):
    work, index = materialize(case,base,dest)
    row = dict(id=case.key, origin='constructed', allowed=case.path, goal=case.goal,
               requirements=case.requirements, start=tree_id(index), suite=case.suite,
               originalTests=case.count, hidden=digest(hidden(case).encode()), checks={})
    for kind, text in variants(case,base).items():
        with tempfile.TemporaryDirectory() as tmp:
            candidate = Path(tmp)/'candidate'
            shutil.copytree(work,candidate)
            if kind!='broken':
                command = ['git','apply','--no-index',str(dest/'grader'/(kind+'.patch'))]
                subprocess.run(command,cwd=candidate,check=True)
            check_scope(index,files(candidate),case.path)
            check((candidate/case.path).read_text()==text,'补丁不匹配')
            judge = Path(tmp)/'judge'
            shutil.copytree(base,judge)
            shutil.copyfile(candidate/case.path,judge/case.path)
            secret = judge/PREFIX/case.unit.split('/')[0]/'CloseoutHiddenTest.java'
            shutil.copyfile(dest/'grader'/secret.name,secret)
            rc = mvn(judge,[case.suite,'CloseoutHiddenTest'],dest/(kind+'.log'))
            main = read_results(judge,case.suite,case.count)
            missed = read_results(judge,'CloseoutHiddenTest',2)
            passed = kind=='reference'
            check((not main and not missed and rc==0) if passed else (missed and rc==1),
                  f'{case.key} {kind}: {main}, {missed}, exit {rc}')
            row['checks'][kind] = dict(file=digest(text.encode()),failed=main,hiddenFailed=missed)
            print(case.key, kind, 'expected', 'pass' if passed else 'rejection', flush=True)
    write_json(dest/'grade.json',row)
    return row


def main(out):
    out.mkdir(parents=True,exist_ok=False)
    with tempfile.TemporaryDirectory() as tmp:
        base = Path(tmp)
        snapshot(base)
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            jobs = [pool.submit(grade,c,base,out/c.key) for c in CASES]
            rows = [job.result() for job in jobs]
    write_json(out/'grades.json',dict(base=BASE,cases=rows))


if __name__=='__main__':
    main(Path(sys.argv[1]).resolve())
