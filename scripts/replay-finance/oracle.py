"""Independent, offline expected values. No application code, provider or model imports."""
from datetime import date
from decimal import Decimal, localcontext
from fractions import Fraction as F
from itertools import product
import json

from matrix import INPUT, ROOT

DATA = json.loads(INPUT.read_text(), parse_float=Decimal)


def rounded(value, places):
    """Round once, ties to even, including negative values. No floating point conversion."""
    units = round(F(value) * 10**places)
    with localcontext() as context:
        context.prec = max(context.prec, len(str(abs(units))))
        return format(Decimal(units).scaleb(-places), f'.{places}f')


def dcf(flows, rate, growth):
    """Start at the continuing value and walk backwards with exact rational numbers."""
    flows = [F(x) for x in flows]
    rate, growth = F(rate), F(growth)
    if not flows or rate <= max(growth, 0) or growth <= -1 or flows[-1] <= 0:
        raise ValueError('invalid perpetuity')
    terminal = flows[-1] * (1+growth) / (rate-growth)
    total, explicit = terminal, F(0)
    for cash in reversed(flows):
        total = (total + cash) / (1+rate)
        explicit = (explicit + cash) / (1+rate)
    # Check the sum independently, before any rounding.
    powers = [(1+rate)**t for t in range(1, len(flows)+1)]
    direct = sum(x/d for x, d in zip(flows, powers)) + terminal/powers[-1]
    if direct != total:
        raise ArithmeticError('inconsistent independent DCF')
    return explicit, total-explicit, total


def grid(sample):
    results = {}
    for i, j in product((-1, 0, 1), repeat=2):
        key = F(sample['wacc']) + F(i,100), F(sample['growth']) + F(j,100)
        r, g = key
        if r > max(0,g) and g > -1:
            results[key] = dcf(sample['fcff'], r, g)
    return results


def check_grid(sample, actual):
    expected = grid(sample)
    if len(actual) != len(expected):
        raise AssertionError('grid cardinality')
    for cell in actual:
        key = F(cell['wacc']), F(cell['growth'])
        if key not in expected:
            raise AssertionError('duplicate or unexpected grid point')
        for name, exact in zip(('pvExplicit', 'pvTerminal', 'value'), expected.pop(key)):
            value = cell[name]
            if type(value) not in (Decimal, int) or F(value) != F(rounded(exact,6)):
                raise AssertionError(f'F2 {key} {name} wrong type, precision or rounding')


def archive():
    directory = ROOT / 'docs/connector/selection/turns'
    seen = 0
    files = sorted(directory.glob('finance-*.json'))
    for file in files:
        rows = json.loads(file.read_text(), parse_float=Decimal)['cases']
        if [row['case'] for row in rows] != list(range(2 if 'filing' in file.name else 5)):
            raise AssertionError('missing archived cases')
        for row in rows:
            result, = row['calculations']
            if row['state'] != 'COMPLETED':
                raise AssertionError('incomplete archive')
            if 'filing' in file.name:
                ok = result['statements']['2025-12-31']['singleQuarter'] == {
                    'revenue':7448252861, 'operatingCash':2872108240}
            elif row['case'] in (0,1):
                ok = len(result['sources']) == 2
                for year, profit, cash in ((2025,110,55),(2024,80,96)):
                    item = result['statements'][str(year)+'-12-31']
                    ok &= F(item['operatingCashToNetIncome']) == F(cash,profit)
                    ok &= item['netIncomeMinusOperatingCash'] == profit-cash
                    for field in ('netIncome','operatingCash'):
                        ok &= item['inputs'][field]['reference'].partition('#')[0] in result['sources']
            elif row['case'] == 2:
                ok = result['statements']['2025-06-30']['singleQuarter'] == {'netIncome':15,'operatingCash':4}
            elif row['case'] == 3:
                check_grid(DATA['dcf'][3], result['enterpriseValues'])
                ok = True
            else:
                item = result['statements']['2025-12-31']
                ok = (item['balanceResidual'], item['cashResidual']) == (-2,3)
            if not ok:
                raise AssertionError((file.name,row['case']))
            seen += 1
    if len(files) != 6 or seen != 21:
        raise AssertionError('archive coverage')


def basis(snapshot, scale=1, price='0', fx='0'):
    p = DATA['portfolio']
    a,b,rate = p['snapshots'][snapshot]['rows']
    lots = {item['instrument']:F(item['quantity'])*scale for item in p['positions']}
    local = lots[a['instrument']] * F(a['price'])
    foreign = lots[b['instrument']] * F(b['price']) * (1+F(price)) * F(rate['rate']) * (1+F(fx))
    if (rate['base'], rate['quote']) != (b['currency'], p['currency']):
        raise ValueError('incorrect rate direction')
    return local, foreign


def rounds(scale=1):
    result = []
    for snapshot, price in [(0,0),(0,'0.10'),(0,0),(1,0)]:
        local, hk = basis(snapshot, scale, price)
        net = local + hk
        result.append(dict(net=net, hk=rounded(hk/net,4), local=rounded(local/net,4),
                           change=rounded(net/sum(basis(0,scale))-1,4)))
    return result


def alternative():
    other = DATA['alternative']
    rate = {c:F(x) for c,x in other['CNYPerUnit'].items()}
    cash = lambda name: sum(F(x) * rate[c] for c,x in other[name].items())
    exposures = [F(q)*F(price)*F(multiplier)*rate[ccy] for _,q,price,ccy,multiplier in other['quotes']]
    return cash('cash') - cash('liabilities') + sum(exposures)


def visible(view, cutoff, versions, allowed=True):
    if not allowed:
        return None
    eligible = []
    for item in versions:
        if item.get('private'):
            if view != 'system' or item.get('confirmedAt') is None:
                continue
            times = [item['confirmedAt']]
        else:
            times = [item.get('publishedAt')]
        if view == 'provider':
            times.append(item.get('sourceAvailableAt'))
        if view == 'system':
            times.extend([item.get('receivedAt'),item.get('validatedAt')])
        if all(x is not None and x <= cutoff for x in times):
            eligible.append(item)
    if not eligible:
        return None
    last = max(eligible, key=lambda x:x['rev'])
    return None if last.get('withdrawn') else int(last['value'])


def quarter(early, late, allowed=True):
    # This control pair has the same issuer, field, currency, start date and consolidation.
    if not allowed or not early or not early.get('comparable') or early['comparable'] != late['comparable']:
        return None
    if early['basis'] != 'ytd' or late['basis'] != 'ytd':
        return None
    a,b = (date.fromisoformat(r['end']) for r in (early,late))
    if a.year != b.year or b.month - a.month != 3:
        return None
    return (F(late['cfo']) - F(early['cfo'])) * F(DATA['filings']['scale'])


def annual_roots(cash):
    """Only for three dated flows exactly one year apart. Solve in 1+r, no iterative solver."""
    a,b,c = map(Decimal,cash)
    with localcontext() as context:
        context.prec = 55
        discriminant = b*b - 4*a*c
        if discriminant < 0:
            return []
        roots = {(-b + sign*discriminant.sqrt())/(2*a) - 1 for sign in (-1,1)}
        return sorted(r for r in roots if r > -1)


def performance():
    p = DATA['performance']
    if p['days'] != [0,365,730] or len(p['before']) != 2:
        raise ValueError('missing flow boundary')
    opening, added, closing = p['external']
    before, final = p['before']
    if final != closing:
        raise ValueError('unreconciled ending value')
    twr = F(before,-opening)*F(final,before-added)-1
    return twr, annual_roots(p['external'])


def v1_vectors():
    """Inputs and independent per-cell expected values for the isolated JVM assertions."""
    for sample in DATA['dcf']:
        cells = []
        for (r,g), fields in grid(sample).items():
            cells.append([rounded(r,8),rounded(g,8),*(rounded(v,6) for v in fields)])
        yield dict(dcf={key:str(value) if isinstance(value, Decimal) else value for key,value in sample.items()
                        if key != 'fcff'}, flows=[str(v) for v in sample['fcff']], expected=cells)
