"""Aggregate sealed Flash reports offline. Keep first proposals separate from retries."""
from hashlib import sha256
import json
from math import ceil
from pathlib import Path
from statistics import median
import sys


def load(path):
    report=json.loads(path.read_text())
    raw=(path.parent/report['suite']).read_bytes()
    if sha256(raw).hexdigest()!=report['sha256']:
        raise ValueError(f'Changed questions in {path}')
    tasks=[t for t in json.loads(raw)['tasks'] for _ in t['queries']]
    if [r['case'] for r in report['cases']]!=list(range(len(tasks))):
        raise ValueError(f'Incomplete report in {path}')
    for task,r in zip(tasks,report['cases']):
        names=[name for name,_ in r['proposals']]
        targets={name for name,_ in task['expected']}
        scoped=bool(names) and len(names)==len(set(names)) and set(names)<=targets
        yield len(task['expected']),dict(r,scoped=scoped)


def summarize(rows):
    required=[r for n,r in rows if n]
    skipped=[r for n,r in rows if not n]
    times=sorted(r['seconds'] for _,r in rows)
    def completed(n,r):
        if r['state']!='COMPLETED' or not r['covered']:return False
        return r['exact'] if n else r['selected'] and not r['calls']
    def setup(r):
        return any('connector_request' in step for step in r['toolsPerStep'])
    print('cases',len(rows),'tool+account',sum(r['scoped'] for r in required),'proposed',sum(r['selected'] for r in required),'/',len(required),
          'dispatched',sum(r['firstBatch'] for r in required),
          'abstained',sum(r['selected'] and not r['calls'] and r['state']=='COMPLETED' for r in skipped),'/',len(skipped),
          'literal',sum(r['ok'] for _,r in rows),
          'model',sum(r['steps'] for _,r in rows),'reads',sum(len(r['calls']) for _,r in rows),
          'p50/p95',round(median(times),3),times[ceil(.95*len(rows))-1])
    if all('covered' in r for _,r in rows):
        print('normalized',sum(completed(n,r) for n,r in rows),
              'interrupted',sum(r['state']!='COMPLETED' for _,r in rows))
        if all('toolsPerStep' in r for _,r in rows):
            print('setup proposals in',sum(setup(r) for _,r in rows),'cases',
                  'clean',sum(completed(n,r) and not setup(r) for n,r in rows),
                  'first read step p50',median(r['firstReadStep'] for r in required if r['calls']) if any(r['calls'] for r in required) else '-')


if __name__=='__main__':
    if len(sys.argv)<2:sys.exit('Supply one or more saved report paths')
    summarize([pair for name in sys.argv[1:] for pair in load(Path(name))])
