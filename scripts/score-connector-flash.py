"""Aggregate sealed Flash reports offline. Keep first proposals separate from retries."""
from hashlib import sha256
import json
from math import ceil
from pathlib import Path
from statistics import median
import sys
from connector_scoring import equivalent, matches, contains_fact, recall_at_five


def covered(task,answer):
    return bool(answer) and all(contains_fact(answer,v) for v in task['facts']) and not any(
            contains_fact(answer,v) for v in task.get('forbidden',[]))


def load(path):
    report=json.loads(path.read_text())
    raw=(path.parent/report['suite']).read_bytes()
    if sha256(raw).hexdigest()!=report['sha256']:
        raise ValueError(f'Changed questions in {path}')
    suite=json.loads(raw)
    tasks=[t for t in suite['tasks'] for _ in t['queries']]
    if [r['case'] for r in report['cases']]!=list(range(len(tasks))):
        raise ValueError(f'Incomplete report in {path}')
    sites=set(suite.get('sites',{}).values())
    # Match the account on the loopback server, including the resource in multi-account comparisons.
    def account(op):
        prefix=op.partition('_')[0]
        return prefix if prefix in sites else None
    for task,r in zip(tasks,report['cases']):
        expected=task['expected']
        targets={name for name,_ in expected}
        names=[k if k in targets else equivalent(k,p)[0] for k,p in r['proposals']]
        if 'schemas' in report:
            metadata=report['schemas']
            if r['batch']!=r['calls'][:len(r['batch'])] or bool(r['batch'])!=bool(r['calls']):
                raise ValueError(f'Invalid first batch in {path} case {r["case"]}')
            if (r['effort']!='high' or r['thinking']!='enabled' or r['repeat']+1!=report['round']
                    or r['recall5']!=recall_at_five(expected,r['pages'])):
                raise ValueError(f'Unexpected effort, round or recall in {path} case {r["case"]}')
            for field,key in [('selected','proposals'),('firstBatch','batch'),('exact','calls')]:
                correct=matches(r[key],expected,metadata,suite)
                if field=='exact':correct=correct and len(r[key])==len(expected)
                if r[field]!=correct:raise ValueError(f'Invalid {field} score in {path} case {r["case"]}')
            if covered(task,r['answer'])!=r['covered']:raise ValueError(f'Invalid evidence score in {path} case {r["case"]}')
        scoped=bool(names) and len(names)==len(set(names)) and set(names)<=targets
        def in_scope(op,params):
            site=account(op)
            return any(site==account(k) and (site is None or not isinstance(params,dict)
                       or 'identifier' not in params or params['identifier']==v.get('identifier')) for k,v in expected)
        wrong_account=any(not in_scope(k,v) for k,v in r['calls'])
        yield len(expected),dict(r,scoped=scoped,wrong_account=wrong_account)


def completed(n,r):
    if r['state']!='COMPLETED' or not r['covered']:return False
    return r['exact'] if n else r['selected'] and not r['calls']


def gate(rows):
    # Each round stands alone. Never average away a miss or accept an empty denominator.
    reads=[r for n,r in rows if n]
    skipped=[r for n,r in rows if not n]
    checks={
        'recall':([value for r in reads for value in r['recall5']],95),
        'first batch':([r['firstBatch'] for r in reads],95),
        'whole turn':([completed(n,r) for n,r in rows],90),
        'no business read':([completed(0,r) for r in skipped],95),
    }
    for name,(scores,threshold) in checks.items():
        print(name, sum(scores),'/',len(scores), 'minimum',threshold)
    scope_errors=sum(r['wrong_account'] for _,r in rows)
    print('unexpected account or unrequested source on no-read turn',scope_errors)
    return not scope_errors and all(scores and sum(scores)*100>=threshold*len(scores) for scores,threshold in checks.values())


def seal(suite,catalog,build,prefix,logs):
    """Export only benchmark evidence. No raw model envelopes, credentials or hidden thoughts."""
    definitions={t['name']:t['inputSchema'] for listing in json.loads(catalog.read_text()).values() for t in listing}
    info=json.loads(suite.read_text())
    visible={k for t in info['tasks'] for k,_ in t['expected']}
    schemas={k:{'inputSchema':{'properties':{field:{'default':p['default']} if 'default' in p else {}
            for field,p in schema.get('properties',{}).items()}}} for k,schema in definitions.items() if k in visible}
    tasks=[t for t in info['tasks'] for _ in t['queries']]
    rounds={}
    for path in logs:
        for line in path.read_text().splitlines():
            if not line.startswith('{"effort"'):continue
            case=json.loads(line)
            fields='case repeat state effort thinking selected firstBatch exact covered ok proposals batch calls pages recall5 steps firstReadStep seconds tokens answer'.split()
            row={k:case[k] for k in fields}
            # Keep the live evaluator's result alongside any later presentation-only correction.
            normalized=covered(tasks[row['case']],row['answer'])
            if row['covered']!=normalized:
                row['liveCovered']=row['covered']
                row['covered']=normalized
            row['toolsPerStep']=[['connector_op' if name.startswith('connector_op_') else name for name in step]
                                 for step in case['toolsPerStep']]
            if case.get('calculations'):row['calculations']=case['calculations']
            rounds.setdefault(case['repeat']+1,[]).append(row)
    if not rounds:raise ValueError('No measurements')
    for number,cases in sorted(rounds.items()):
        target=suite.with_name(f'{prefix}-{suite.stem}-{number}.json')
        report=dict(suite=suite.name,sha256=sha256(suite.read_bytes()).hexdigest(),build=build,
                    model='deepseek-flash',catalog=sha256(catalog.read_bytes()).hexdigest(),
                    round=number,schemas=schemas,cases=sorted(cases,key=lambda r:r['case']))
        serialized=json.dumps(report,ensure_ascii=False,separators=(',',':')).replace('{"case":','\n{"case":')+'\n'
        if any(t in serialized for t in ('Bearer ','sk-','/Users/','127.0.0.1','Authorization:','api.deepseek.com')):
            raise ValueError('Inspect potential sensitive output locally')
        # Prevent an incomplete shard or invalid score from replacing previous evidence.
        if target.exists():raise FileExistsError(target)
        temp=target.with_suffix('.pending')
        temp.write_text(serialized)
        try:
            list(load(temp))
            temp.rename(target)
        finally:
            temp.unlink(missing_ok=True)
        print(target)


def check_rounds(paths):
    rounds={}
    builds=set()
    for path in paths:
        raw=json.loads(path.read_text())
        if 'schemas' not in raw or raw.get('model')!='deepseek-flash' or not raw.get('catalog'):
            raise ValueError('Expected a sealed DeepSeek Flash report with contract fingerprint')
        builds.add((raw['build'],raw['model'],raw['catalog']))
        suite,number=raw['suite'],raw['round']
        part=rounds.setdefault(number,{})
        if suite in part:raise ValueError('Duplicate run')
        part[suite]=list(load(path))
    if len(builds)!=1 or sorted(rounds)!=[1,2,3] or len({frozenset(r) for r in rounds.values()})!=1:
        raise ValueError('Supply the same suites for all three rounds')
    passed=True
    for number,parts in sorted(rounds.items()):
        rows=[item for values in parts.values() for item in values]
        print('Round',number)
        summarize(rows)
        for name,values in sorted(parts.items()):
            print(name,'first batch',sum(r['firstBatch'] for n,r in values if n),'/',sum(bool(n) for n,_ in values),
                  'whole',sum(completed(n,r) for n,r in values),'/',len(values))
        passed=gate(rows) and passed
    print('Review clarification quality and permission boundaries separately.')
    return passed


def summarize(rows):
    required=[r for n,r in rows if n]
    skipped=[r for n,r in rows if not n]
    times=sorted(r['seconds'] for _,r in rows)
    def setup(r):
        return any('connector_request' in step for step in r['toolsPerStep'])
    print('cases',len(rows),'tool+account',sum(r['scoped'] for r in required),'proposed',sum(r['selected'] for r in required),'/',len(required),
          'dispatched',sum(r['firstBatch'] for r in required),
          'abstained',sum(r['selected'] and not r['calls'] and r['state']=='COMPLETED' for r in skipped),'/',len(skipped),
          'literal',sum(r['ok'] for _,r in rows),
          'model',sum(r['steps'] for _,r in rows),'reads',sum(len(r['calls']) for _,r in rows),
          'p50/p95',round(median(times),3),times[ceil(.95*len(rows))-1])
    if all('covered' in r for _,r in rows):
        print('calls over target count',sum(max(0,len(r['calls'])-n) for n,r in rows),
              'tasks with extra calls',sum(len(r['calls'])>n for n,r in rows),
              'tasks with incomplete calls',sum(len(r['calls'])<n for n,r in rows))
        recall=[value for r in required for value in r.get('recall5',[])]
        if recall:print('recall@5',sum(recall),'/',len(recall))
        print('normalized',sum(completed(n,r) for n,r in rows),
              'interrupted',sum(r['state']!='COMPLETED' for _,r in rows))
        if all('toolsPerStep' in r for _,r in rows):
            print('setup proposals in',sum(setup(r) for _,r in rows),'cases',
                  'clean',sum(completed(n,r) and not setup(r) for n,r in rows),
                  'first read step p50',median(r['firstReadStep'] for r in required if r['calls']) if any(r['calls'] for r in required) else '-')


if __name__=='__main__':
    if len(sys.argv)<2:sys.exit('Supply one or more saved report paths')
    if sys.argv[1]=='--seal':
        if len(sys.argv)<7:sys.exit('--seal SUITE CATALOG BUILD_SHA256 PREFIX LOG...')
        seal(Path(sys.argv[2]),Path(sys.argv[3]),sys.argv[4],sys.argv[5],map(Path,sys.argv[6:]))
        sys.exit(0)
    if sys.argv[1]=='--gate':
        sys.exit(0 if check_rounds(map(Path,sys.argv[2:])) else 1)
    summarize([pair for name in sys.argv[1:] for pair in load(Path(name))])
