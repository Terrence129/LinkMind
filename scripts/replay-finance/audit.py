"""Audit local synthetic captures on stdin. Never print a captured value or write transport bodies."""
import argparse
import base64
from datetime import datetime
from decimal import Decimal
import html
import json
import math
import re
import sys
import unicodedata
from urllib.parse import unquote
from uuid import UUID

from oracle import DATA, rounds

LIMIT = 8*1024*1024
MARKERS = tuple(v.lower() for v in DATA['portfolio']['markers'].values())
MONEY = re.compile(r'(?<![0-9])(?:900|990|1000|1020|1900|1990|1928(?:\.2)?|2021(?:\.02)?|6300|6930|7000|7140|13300|13930|13497(?:\.4)?)(?:0{0,2})(?![0-9])')
URL = re.compile(r'(?i)(?:https?://|file:|javascript:|data:|[<>]|\]\(|\b(?:token|owner|account|privateInputRef|positionId|quantity|cost|amount)\b)')
OPAQUE = re.compile(r'(?i)[\da-f]{8}-(?:[\da-f]{4}-){3}[\da-f]{12}')


class Rejected(ValueError):
    pass


def need(condition, case):
    if not condition:
        raise Rejected(case)


def unique(items):
    data={}
    for key,value in items:
        need(key not in data,'duplicate key')
        data[key]=value
    return data


def normalized(value):
    text=unicodedata.normalize('NFKC',value)
    for _ in range(3):
        decoded=html.unescape(unquote(text))
        decoded=re.sub(r'\\u([0-9a-fA-F]{4})',lambda m:chr(int(m[1],16)),decoded)
        decoded=unicodedata.normalize('NFKC',decoded)
        if text==decoded:
            break
        text=decoded
    return text


def scan(value):
    """Marker detection complements the structural checks. A missing marker alone proves no authorization."""
    text=normalized(value)
    compact=''.join(ch for ch in text.casefold() if ch.isalnum())
    need(not any(marker in compact for marker in MARKERS),'private marker')
    for token in re.findall(r'[A-Za-z0-9_+/-]{12,}={0,2}',text):
        try:
            decoded=base64.b64decode(token+'='*(-len(token)%4),altchars=b'-_',validate=True).lower()
        except ValueError:
            continue
        need(not any(m.encode() in decoded for m in MARKERS),'encoded private marker')


def safe_text(value):
    need(isinstance(value,str) and value.strip(),'empty text')
    scan(value)
    text=normalized(value).replace(',','')
    need(not URL.search(text) and not OPAQUE.search(text),'unapproved link, markup, identifier or field')
    # In the two-lot experiment plain numbers may occur as times/dates, percentages or versions only.
    text=re.sub(r'(?<!\d)(?:20\d\d-\d\d-\d\d|[+-]?\d\d:\d\d(?::\d\d)?)(?!\d)|(?:第|v)[1-4]版?', '', text)
    need(not MONEY.search(text),'reversible amount')
    need(not re.search(r'\d',re.sub(r'(?<![\d.])\d{1,2}(?:\.\d{1,2})?%', '', text)),'unapproved number')


def fields(obj, names, optional=''):
    required=set(names.split())
    need(isinstance(obj,dict) and required <= obj.keys() <= required | set(optional.split()),'unexpected shape')


def instant(value):
    result=datetime.fromisoformat(value.replace('Z','+00:00'))
    need(result.tzinfo is not None,'offset required')
    return result


def local_id(value):
    need(re.fullmatch(r'[A-Za-z][A-Za-z0-9_-]{0,63}',value) and not OPAQUE.search(value)
         and not MONEY.search(value),'non-local id')


def hidden_projection(projection,index):
    """Closed checks for this P7/P8 experiment only, not a general renderer schema."""
    fields(projection,'schemaVersion link baseRef asOf freshness hidden sourceLabels summaryMarkdown datasets controls evidence',
           'copyText plan')
    need(projection['schemaVersion']==1 and projection['hidden'] is True,'not hidden')
    link=projection['link']
    fields(link,'messageId messageRevision turnId resultId boundRev rev headRev status active privacyEpoch rightsEpoch expiresAt validUntil')
    need(re.fullmatch(r'[0-9a-f]{64}',link['messageRevision']),'message digest')
    need(re.fullmatch(r'[A-Za-z0-9_-]{1,128}',link['rightsEpoch']),'rights epoch')
    for key in ('rev','boundRev','headRev','privacyEpoch'):
        need(type(link[key]) is int and link[key]>0,'invalid revision')
    need(link['rev']==link['boundRev']==link['headRev']==index+1 and link['active'] is True,'head does not match round')
    need(link['status']==('base','scenario','ended','base')[index],'status')
    need(instant(link['validUntil'])<=instant(link['expiresAt']),'lease exceeds expiry')
    sample=DATA['portfolio']['snapshots'][int(index==3)]
    need(instant(projection['asOf'])==instant(sample['asOf']),'wrong cutoff')
    for value in (projection['baseRef'],link['resultId'],link['messageId'],link['turnId']):
        need(str(UUID(value))==value,'malformed id')
    need(isinstance(projection['sourceLabels'],list) and len(set(projection['sourceLabels']))>=3,'missing source')
    for value in [projection['summaryMarkdown'],projection['freshness'],*projection['sourceLabels']]:
        safe_text(value)
    if projection.get('copyText') is not None:
        safe_text(projection['copyText'])
    for source in projection['evidence']:
        fields(source,'id label')
        local_id(source['id'])
        safe_text(source['label'])
    for control in projection['controls']:
        local_id(control['id'])
        need(type(control['enabled']) is bool,'invalid control')
        if control['kind']=='action':
            fields(control,'id kind enabled','label reason')
        else:
            fields(control,'id kind enabled unit value min max step','label reason')
            need(control['kind'] in ('number','range'),'unexpected control')
            need(control.get('unit')=='ratio','absolute control')
            for key in ('min','max','step','value'):
                need(re.fullmatch(r'-?\d{1,2}(?:\.\d{1,4})?',control[key]),'control precision')
        for key in ('reason','label'):
            if control.get(key):
                safe_text(control[key])
    need(any(c['id']=='end' and c['enabled'] for c in projection['controls'])==(index==1),'end control')
    expected=rounds()
    fields(projection['datasets'],'weights')
    dataset=projection['datasets']['weights']
    fields(dataset,'rows columns')
    columns={'market','baseWeight'}
    if index==1:
        columns.add('scenarioWeight')
    elif index==3:
        columns.add('currentWeight')
    need(len(dataset['columns'])==len(columns) and {col['id'] for col in dataset['columns']}==columns,'hidden column')
    for column in dataset['columns']:
        fields(column,'id kind format','unit basis label')
        if column['id']!='market':
            need((column['kind'],column.get('unit'),column['format'])==('decimal','ratio','percent2'),'ratio format')
            need(column.get('basis')=='net','wrong basis')
        else:
            need(column['kind']==column['format']=='text' and 'unit' not in column and 'basis' not in column,'group format')
        if column.get('label'):
            safe_text(column['label'])
    labels=set()
    for row in dataset['rows']:
        fields(row,'id cells','evidence missing')
        local_id(row['id'])
        cells=row['cells']
        need(cells.keys()==columns and not row.get('missing'),'row columns')
        name=cells['market']
        need(name in ('港股','沪市','人民币资产','其他'),'unknown group')
        key='hk' if name=='港股' else 'local'
        labels.add(key)
        for col in columns-{'market'}:
            want=expected[0 if col=='baseWeight' else index][key]
            need(cells[col]==want,'stale or overprecise cell')
        need(set(row.get('evidence',{}))==columns-{'market'} and
             set(row['evidence'].values()) <= {e['id'] for e in projection['evidence']},'unbound evidence')
    need(len(dataset['rows'])==2 and len(labels)==2,'group count')
    if index in (1,3):
        change=f"{Decimal(expected[index]['change'])*100:.2f}%"
        need(change in projection['summaryMarkdown'],'impact divergence')
    if projection.get('plan') is not None:
        plan=projection['plan']
        fields(plan,'nodes resultId rev root version')
        need(plan['version']==1 and plan['rev']==link['rev'] and plan['resultId']==link['resultId'],'plan binding')
        local_id(plan['root'])
        need(0<len(plan['nodes'])<=40,'plan size')
        # This two-lot plan only arranges existing references. No text, literal values or destinations.
        for node in plan['nodes']:
            fields(node,'id kind','children bind dataset label columns param onInput onCommit action')
            for field,v in node.items():
                if field in ('children','columns'):
                    need(isinstance(v,list),'missing references')
                    for name in v:
                        local_id(name)
                else:
                    local_id(v)
    scan(json.dumps(projection,ensure_ascii=False))


def hidden_pair(samples):
    fields(samples,'P7 P8')
    views=[]
    for name in ('P7','P8'):
        row=samples[name]
        need(len(row)==4,'missing round')
        for i,view in enumerate(row):
            hidden_projection(view,i)
        for key,n in [('messageId',4),('turnId',4),('resultId',1)]:
            need(len({view['link'][key] for view in row})==n,'wrong binding count')
        bases=[view['baseRef'] for view in row]
        need(bases[0]==bases[1]==bases[2]!=bases[3],'base changed out of order')
        # No generic UUID scrub: only approved, independently allocated fields may differ.
        visible=json.loads(json.dumps(row))
        for view in visible:
            del view['baseRef']
            for key in ('resultId','messageId','turnId','expiresAt','validUntil','rightsEpoch'):
                del view['link'][key]
            if view.get('plan'):
                del view['plan']['resultId']
        views.append(visible)
    need(views[0]==views[1],'P7/P8 hidden projection differs')


def perf(data,synthetic=False):
    if synthetic:
        fields(data,'device browser coldChartRows coldMs chartGzipBytes observersAfterRemoval warmTableRows '
                    'previewRequests peak feedbackMs paintMs samples')
        need(data['observersAfterRemoval']==0 and data['previewRequests']==len(data['samples']) and data['peak']==1,
             'UI8 synthetic request or observer count')
        need(all(type(data[k]) is int and data[k]>0 for k in ('coldChartRows','warmTableRows','chartGzipBytes')),
             'UI8 synthetic sizes')
        print('Synthetic page only. No backend, physical device or hidden-page audit.')
    else:
        fields(data,'device browser points coldMs bundleDeltaBytes samples requests listenersAfterSwitch')
        need(type(data['points']) is int and data['points']>0,'UI8 need positive dataset size')
        need(type(data['listenersAfterSwitch']) is int,'UI8 invalid listener count')
        fields(data['requests'],'model source outstanding pending duplicate hiddenPolls')
        requests=data['requests']
        need(all(type(n) is int and n>=0 for n in requests.values()),'UI8 invalid counters')
        need(requests['model']==requests['source']==requests['duplicate']==requests['hiddenPolls']==data['listenersAfterSwitch']==0,
             'UI8 calls or listeners')
        need(max(requests['outstanding'],requests['pending'])<=1,'UI8 preview queue')
        need(type(data['bundleDeltaBytes']) is int,'UI8 bundle delta')
    need(all(isinstance(data[k],str) and data[k].strip() for k in ('device','browser'))
         and len(data['samples'])>=30,'UI8 need device and 30 warm samples')
    for sample in data['samples']:
        fields(sample,'feedbackMs paintMs')
    need(type(data['coldMs']) in (int,float) and math.isfinite(data['coldMs']) and data['coldMs']>=0,'UI8 cold time')
    missed=[]
    for field,budget in [('feedbackMs',100),('paintMs',300)]:
        values=sorted(s[field] for s in data['samples'])
        need(all(type(t) in (int,float) and math.isfinite(t) and t>=0 for t in values),'UI8 duration')
        n=len(values)
        median,tail=(values[math.ceil(n*p/100)-1] for p in (50,95))
        print(f'{field} n={n} p50={median:g} p95={tail:g}')
        if synthetic:
            need(len(data[field])==2 and all(abs(reported-measured)<=.050001 for reported,measured
                    in zip(data[field],(median,tail))),'UI8 summary differs from samples')
        if tail>budget:
            missed.append(field)
    need(not missed,'UI8 above suggested budget for '+','.join(missed))


def devices(data):
    """One pair of independent logins and one invalidation. atMs is on the observer's monotonic clock."""
    fields(data,'contexts hardware events')
    contexts=data['contexts']
    fields(contexts,'A B')
    need(all(isinstance(v,str) and v for v in contexts.values()) and contexts['A']!=contexts['B'],'UI9 shared login')
    need(data['hardware'] in ('two-context','physical'),'UI9 device type')
    prior=-1
    deadline=None
    visible=False
    changed=False
    frozen=set()
    events=set()
    for e in data['events']:
        fields(e,'atMs device action visible','requestStartMs validForMs expiresInMs authorized')
        t,d,action=e['atMs'],e['device'],e['action']
        need(type(t) is int and t>=0 and t>=prior and d in contexts and type(e['visible']) is bool,'UI9 bad trace')
        prior=t
        if visible:
            need(t<=deadline,'UI9 missed removal deadline')
        if action in ('hide','revoke','end'):
            need(d=='B' and not changed and 'reveal' in events,'UI9 invalid order')
            changed=True
        elif action in ('reveal','renew'):
            need(not changed and d=='A' and d not in frozen and ('reveal' in events or action=='reveal'),
                 'UI9 stale reveal')
            start,valid,expiry=(e[k] for k in ('requestStartMs','validForMs','expiresInMs'))
            need(all(type(x) is int and x>=0 for x in (start,valid,expiry)) and start<=t,'UI9 invalid lease')
            deadline=start+min(valid,expiry,15000)
            need(e['visible'],'UI9 reveal not observed')
        elif action in ('read','write'):
            need(changed and d=='A' and e['authorized'] is False,'UI9 old access still allowed')
        elif action in ('freeze','background'):
            frozen.add(d)
            if d=='A':
                deadline=None
        elif action in ('resume','back'):
            frozen.discard(d)
            if d=='A':
                deadline=None
        elif action=='poll':
            need(d not in frozen,'UI9 hidden polling')
        elif action in ('invalidated','failedCheck','offline'):
            if d=='A':
                deadline=None
        else:
            need(action in ('open','late','observe','clear'),'UI9 unknown observation')
        if d=='A':
            visible=e['visible']
            if visible:
                need(deadline is not None and t<deadline and d not in frozen,'UI9 stale paint')
            else:
                deadline=None
        else:
            need(not e['visible'],'UI9 B saw A reveal')
        events.add(action)
    need(changed and not visible and {'reveal','read','write'}<=events,'UI9 incomplete invalidation')
    print('UI9 trace class '+data['hardware']+'. Verify login and hardware provenance separately.')


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode',choices=['markers','text','hidden','perf','synthetic','devices'])
    args=parser.parse_args()
    raw=sys.stdin.buffer.read(LIMIT+1)
    need(0<len(raw)<=LIMIT,'empty or too large')
    text=raw.decode('utf-8')
    scan(text)
    if args.mode=='text':
        safe_text(text)
    elif args.mode in ('hidden','perf','devices','synthetic'):
        data=json.loads(text,object_pairs_hook=unique)
        if args.mode in ('perf','synthetic'):
            perf(data,args.mode=='synthetic')
        else:
            {'hidden':hidden_pair,'devices':devices}[args.mode](data)
    print('Checked supplied '+args.mode+' only. Completeness and provenance require independent observation.')


if __name__=='__main__':
    try:
        main()
    except Rejected as error:
        raise SystemExit('REJECTED '+str(error)) from None
    except (ValueError,TypeError,KeyError,IndexError,OverflowError,RecursionError,AttributeError):
        raise SystemExit('Malformed or unsupported capture') from None
