"""Translate synthetic controls into actual owner-defined wire inputs, offline."""
from copy import deepcopy
import json
from pathlib import Path
import uuid

from matrix import HERE
from oracle import DATA, alternative, dcf, performance, rounded, rounds, v1_vectors

CHALLENGES = json.loads((HERE/'challenges.json').read_text())


def identifier(name):
    return str(uuid.uuid5(uuid.NAMESPACE_URL,'https://fixture.invalid/finance-q1/'+name))


def local_input(version, snapshot=0, retention='memory'):
    """H PrivateInput.Upload. These are timestamped imports, never realtime quotes."""
    p = DATA['portfolio']
    factor = p['scales'][version]
    base = p['snapshots'][snapshot]
    positions,quotes,fx = [],[],[]
    for item, mic in zip(p['positions'],['XSHG','XHKG'],strict=True):
        positions.append(dict(item,positionId=identifier(version+item['positionId']),market=mic,
                              quantity=str(factor*int(item['quantity'])),instrument=identifier(item['instrument']),
                              corporateActionBasis=p['asOf']))
    for row in base['rows']:
        tick = dict(source=p['markers']['body']+'-'+row['source'],observedAt=row['observedAt'],receivedAt=row['receivedAt'],
                    zone='Asia/Shanghai' if row['source']=='fixture-cn' else 'Asia/Hong_Kong',
                    session='regular' if row['session']=='spot' else row['session'],delayStatus='snapshot')
        if 'price' in row:
            quotes.append(dict(instrument=identifier(row['instrument']),currency=row['currency'],
                               price=row['price'],multiplier='1',corporateActionBasis=p['asOf'],tick=tick))
        else:
            fx.append({'from':row['base'],'to':row['quote'],'rate':row['rate'],'tick':tick})
    return dict(operationId=identifier(f'{version}/{snapshot}/{retention}'),kind='portfolio',retention=retention,
                purposes=['display','calculate','export'],data=dict(asOf=base['asOf'],baseCurrency=p['currency'],
                positions=positions,quotes=quotes,fx=fx,actions=[]))


def replacement(kind):
    """Only quote/FX imports can replace the market without replacing P7 or P8."""
    field={'quote':'quotes','fx':'fx'}[kind]
    upload=local_input('P7',1)
    data=upload['data']
    return dict(upload,operationId=identifier('B1/'+kind),kind=kind,
                data={'asOf':data['asOf'],field:data[field]})


def invalid_inputs():
    for field, value in [('currency',None),('quantity','1e9'),('quantity',1.5),('quantity','0'),('cash','7'),
                         ('market','HK'),('positionId','lot-a'),('owner','V'),('instrument',None)]:
        item = local_input('P7')
        item['data']['positions'][0][field] = value
        yield item
    for bad in ('duplicate','future','delay','zero','inverse','purpose','internal'):
        item = local_input('P7')
        data = item['data']
        if bad == 'duplicate':
            data['positions'].append(data['positions'][0])
        elif bad == 'future':
            data['quotes'][0]['tick']['receivedAt']='2026-06-11T00:00:00Z'
        elif bad == 'delay':
            data['quotes'][0]['tick']['delayStatus']='realtime'
        elif bad == 'zero':
            data['fx'][0]['rate']='0'
        elif bad == 'inverse':
            data['fx'].append(dict(data['fx'][0],**{'from':'CNY','to':'HKD','rate':'1.10'}))
        elif bad == 'purpose':
            item['purposes']=['export']
        else:
            data['rightsRef']=identifier('forged')
        yield item


def bad_plans(good):
    """Use wire strings, preserving duplicate keys. None of these is executed."""
    encode = lambda x:json.dumps(x,ensure_ascii=False,separators=(',',':'))
    yield '{"root":"other",'+encode(good)[1:]
    yield encode(good)+'{}'
    yield encode(good).replace('"kind":"stack"','"kind":"row","kind":"stack"',1)
    for extra in [dict(rev=3),dict(resultId=identifier('unbound')),dict(version=2),dict(root='missing'),
                  dict(css='color:red'),dict(html='<b>Q</b>'),dict(raw={'x':'3'})]:
        yield encode(dict(good,**extra))
    for index,change in [(0,dict(children=['body'])),(0,dict(children=['summary','summary'])),
                         (0,dict(children=['missing'])),(0,dict(children=[])),(1,dict(id='__proto__')),
                         (1,dict(id='constructor')),(1,dict(kind='script')),(1,dict(bind='/private/cash')),
                         (1,dict(id='body')),(1,dict(value='123')),(1,dict(html='<script>void 0</script>')),
                         (1,dict(style='url(https://fixture.invalid/blocked)')),(2,dict(columns=['secret'])),
                         (2,dict(dataset='https://fixture.invalid/data')),(3,dict(param='cashAmount')),
                         (3,dict(onCommit='reveal')),(4,dict(action='send')),(5,dict(bind='unknown'))]:
        plan=deepcopy(good)
        plan['nodes'][index].update(change)
        yield encode(plan)
    for count,chain in [(1,False),(41,False),(7,True)]:
        plan=deepcopy(good)
        root=plan['nodes'][0]
        for i in range(count):
            node=dict(id='item'+str(i),kind='stack',children=root['children']) if chain else dict(
                id='item'+str(i),kind='summary',bind='impact')
            plan['nodes'].append(node)
            if chain:
                root['children']=[node['id']]
                root=node
            elif count>1:
                root['children'].append(node['id'])
        yield encode(plan)
    yield ' '*32769+encode(good)


def probes(projection,fact):
    p = DATA['portfolio']
    values = list(v1_vectors())
    for vector,source in zip(values,DATA['dcf'],strict=True):
        result = dcf(source['fcff'],source['wacc'],source['growth'])
        vector['exact'] = dict(zip(('pvExplicit','pvTerminal','enterpriseValue'),[rounded(x,28) for x in result]))
    return dict(portfolios=[local_input(name,i) for name in p['scales'] for i in (0,1)],
                replacement=[replacement(kind) for kind in ('quote','fx')],
                dcf=values,
                invalid=list(invalid_inputs()), projection=projection, badPlans=list(bad_plans(projection['plan'])),
                rounds=[dict(row,net=rounded(row['net'],2)) for row in rounds()],
                transition=CHALLENGES['transition'],fact=fact,views=DATA['views'],cutoffs=DATA['cutoffs'],
                versions=DATA['versions'],filings=DATA['filings'],alternative=DATA['alternative'],
                otherNet=rounded(alternative(),4),mwr=str(performance()[1][0]))


def write_imports(path):
    """For a later isolated browser run only. Never overwrite a prior sample."""
    folder = Path(path)
    folder.mkdir(exist_ok=False,mode=0o700,parents=True)
    files={name+'-B0':local_input(name) for name in ('P7','P8')}
    files.update({'B1-'+kind:replacement(kind) for kind in ('quote','fx')})
    for name,upload in files.items():
        filename=name+'-'+DATA['portfolio']['markers']['name']+'.json'
        (folder/filename).write_text(json.dumps(upload['data'],ensure_ascii=False,indent=2)+'\n')


if __name__ == '__main__':
    from matrix import ROOT
    target = ROOT/'backend/target'/('qa-inputs-'+uuid.uuid4().hex)
    write_imports(target)
    print('Local synthetic snapshots only:',target.relative_to(ROOT))
