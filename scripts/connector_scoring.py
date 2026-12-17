"""Pure scoring shared by the loopback service, the live evaluator and sealed offline reports."""
import re

# Only these parameter shapes supply the same latest unit NAV. Preserve the actual operation in the trace.
NAV = 'get_fund_performance_nav'
SNAPSHOT = NAV+'_snapshot'

def equivalent(op,args):
    if op==NAV and isinstance(args,dict) and args.keys()<= {'thscode','nav_type'} and args.get('nav_type','unit,adj') in ('unit','unit,adj'):
        code=args.get('thscode')
        if isinstance(code,str) and code and ',' not in code:
            return SNAPSHOT,{'thscodes':code}
    return op,args


def recall_at_five(expected,pages):
    return [any(k in page[:5] or k==SNAPSHOT and NAV in page[:5] for page in pages) for k,_ in expected]


def matches(batch,expected,metadata,suite):
    if not expected: return not batch
    targets=dict(expected)
    batch=[equivalent(k,v) if k not in targets else (k,v) for k,v in batch]
    if not batch or len(set(k for k,_ in batch))!=len(batch):return False
    for op,params in batch:
        wanted=targets.get(op)
        if wanted is None or not isinstance(params,dict) or not wanted.items()<=params.items():return False
        # A bounded daily-bar request is equivalent only when it includes the fixture's last complete trading day.
        windows=(suite or {}).get('latestDaily',{})
        if op in windows and ('start' in params or 'end' in params) and not ('start' in wanted or 'end' in wanted):
            start,end=params.get('start'),params.get('end')
            if type(start)!=int or type(end)!=int or not start<=windows[op]<=end or end-start>366*86400000:return False
            params={k:v for k,v in params.items() if k not in ('start','end')}
        # Optional arguments cannot change a requested scope, stage or period.
        properties=metadata.get(op,{}).get('inputSchema',{}).get('properties',{})
        for k in params.keys()-wanted.keys():
            if suite and 'records' in suite:
                if k=='limit' and type(params[k]) is int and k in properties and 0<params[k]<=suite.get('maxLimit',{}).get(op,0):continue
                if k not in properties or 'default' not in properties[k] or params[k]!=properties[k]['default']:return False
                continue
            if params[k]!=properties.get(k,{}).get('default') and k not in ('limit','offset'): return False
    return True

def contains_fact(answer,value):
    """Formatting tolerance for offline evidence checks only. Never infer unit conversions."""
    text=str(value)
    date=re.fullmatch(r'(\d{4})-(\d{2})-(\d{2})',text)
    if date:
        y,m,d=map(int,date.groups())
        return bool(re.search(rf'(?<!\d){y}(?:年0?{m}月0?{d}日|[-/]0?{m}[-/]0?{d})(?!\d)',re.sub(r'\s+','',answer)))
    if re.fullmatch(r'-?\d+(?:\.\d+)?%?',text):
        answer=re.sub(r'(?<=\d),(?=\d{3}(?!\d))','',answer.replace('−','-'))
        # Only numeric integers permit extra zero decimal places. Preserve quoted precision and percentages.
        suffix=r'(?:\.0+)?' if type(value) is int else ''
        return bool(re.search(r'(?<![.\d-])'+re.escape(text)+suffix+r'(?!\d|\.\d|\s*%)',answer))
    return text in answer
