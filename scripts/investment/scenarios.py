"""Fixed synthetic inputs for a loopback chat model. Never supply a result or a product identifier."""
import json
import uuid
from dataclasses import dataclass, field


@dataclass(frozen=True)
class Step:
    prompt: str
    tool: str = ''
    args: dict = field(default_factory=dict)
    files: tuple = ()
    reply: tuple = ()


def market(kind):
    timestamp = '2026-06-10T10:00:00+08:00' if kind == 'portfolio' else '2026-06-10T10:05:00+08:00'
    tick = dict(source='synthetic', observedAt=timestamp, receivedAt=timestamp,
                zone='Asia/Hong_Kong', session='regular', delayStatus='snapshot')
    positions, quotes = [], []
    for index, (venue, currency) in enumerate([('XSHG', 'CNY'), ('XHKG', 'HKD')]):
        issue = dict(instrument=str(uuid.UUID(int=101+index)), currency=currency,
                     corporateActionBasis='2026-05-01T02:00:00Z')
        positions.append(dict(issue, positionId=str(uuid.UUID(int=201+index)), kind='security',
                              market=venue, quantity='10'))
        quotes.append(dict(issue, price='102' if index and kind == 'quote' else '100',
                           multiplier='1', tick=tick))
    data = dict(asOf=timestamp)
    if kind == 'portfolio':
        data.update(baseCurrency='CNY', positions=positions)
    if kind != 'fx':
        data['quotes'] = quotes
    if kind != 'quote':
        data['fx'] = [{'from': 'HKD', 'to': 'CNY', 'rate': '0.91' if kind == 'fx' else '0.90', 'tick': tick}]
    return data


def filing(half):
    return {'rows': [
        dict(metric='operatingCash', raw=value, unit='money', currency='CNY', scale='10000',
             sign='reported', decimals=0,
             period=dict(start='2025-01-01', end=end, basis='ytd', fiscalYear=2025, zone='Asia/Shanghai'),
             taxonomy='local', taxonomyVersion='1', scope='consolidated', attribution='all',
             comparabilityId='baseline', dimensions={}, locator='合成 X 经营现金流 '+end)
        for end, value in [('2025-03-31', '8'), ('2025-06-30', half)]
    ]}


def allocation():
    data = market('portfolio')
    for index, (kind, cash) in enumerate([('cash', '300'), ('liability', '200')]):
        data['positions'].append(dict(positionId=str(uuid.UUID(int=301+index)),
                                      kind=kind, currency='CNY', cash=cash))
    return data


# File contents match the local importer, without its request envelope.
SAMPLES = {
    'P7-B0': ('portfolio', market('portfolio')), 'B1-quotes': ('quote', market('quote')),
    'B1-fx': ('fx', market('fx')), 'X': ('filing', filing('12')), 'X-revised': ('filing', filing('11')),
    'allocation': ('portfolio', allocation())
}


def assumption(role, value, unit, scale=1):
    forecast = role.startswith('fcff')
    year = 2025 + int(role[4:]) if forecast else 2025
    quantity = dict(value=str(value), unit=unit, scale=scale, currency='CNY' if unit == 'money' else None,
                    metric='fcff' if forecast else role, subject='合成 Z', scope='consolidated',
                    comparabilityId='synthetic', period=dict(
                        start=f'{year}-01-01' if forecast else '2025-12-31', end=f'{year}-12-31',
                        fiscalYear=year, quarter=4, basis='forecast' if forecast else 'instant'))
    return dict(role=role, literal=dict(author='assistant', basis='synthetic model assumption', quantity=quantity))


def dcf(flows, name=None, wacc='0.10', growth='0'):
    inputs = [assumption('wacc', wacc, 'ratio'), assumption('growth', growth, 'ratio'),
              assumption('stable', '1', 'number')]
    inputs += [assumption(f'fcff{i}', value, 'money', 1_000_000 if name else 1)
               for i, value in enumerate(flows, start=1)]
    prompt = f'合成 Z 的年末企业自由现金流恒为 100 元，折现率 10%，永续增长率 0%，显式期 {len(flows)} 年。请估值。'
    if name:
        bridge = dict(excessCash=100, nonOperatingInvestments=50, interestBearingDebt=200,
                      minority=20, preferred=0, otherClaims=0)
        inputs += [assumption(role, value, 'money', 1_000_000) for role, value in bridge.items()]
        inputs += [assumption('investmentIncluded', 0, 'number'), assumption('minorityIncluded', 1, 'number'),
                   assumption('dilutedShares', 100, 'shares', 1_000_000)]
        prompt = f'请按合成 Z 的{name}假设估值，五年现金流为 {flows} 百万元，折现率 {wacc}、永续增长率 {growth}。'
    return Step(prompt, 'financial_analysis', dict(method='dcf', version='2', operands=inputs))


def quarter(name):
    return Step('根据本次附上的合成 X 表格，计算二季度经营现金流。', 'financial_analysis',
                dict(method='quarter', version='2', operands=[
                    dict(role=role, field=dict(metric='operatingCash', end=end))
                    for role, end in [('current', '2025-06-30'), ('previous', '2025-03-31')]]), (name,))


def draft():
    table = dict(root='one', nodes=[dict(id='one', kind='table', dataset='claims',
                                         label='kind', columns=['finding', 'state'])])
    claim = dict(kind='hypothesis', text='服务增量现金贡献可能抵消设备毛利损失', horizon='两年',
                 state='pending', nextCheck='2027-06-01', alternatives=['渠道提前备货'],
                 invalidation='连续两年服务增量现金贡献均低于设备毛利损失',
                 evidence=[dict(role='gap', gap='服务续签率未披露')])
    return Step('请将服务续签能否抵消设备降价记录为合成公司的两年期研究草稿，列出反例与信息缺口。',
                'save_research', dict(expectedHead=0, subject='合成公司', asOf='2026-06-10T02:00:00Z',
                view='system', method='challenge', change='比较服务贡献与设备损失',
                claims=[claim], plan=json.dumps(table)))


def annual(revised):
    periods = []
    for year, (income, cash) in enumerate(zip([40, 50, 60, 55, 50],
                                              [44, 30, None, -8 if revised else -5, 58]), 2021):
        values = dict(end=f'{year}-12-31', basis='annual', netIncome=income*10000)
        if cash is not None:
            values['operatingCash'] = cash*10000
        periods.append(values)
    prompt = ('将 2024 年经营现金流订正为负 8 万元，保留原报，再对照差额。' if revised else
              '合成 Y 的 2021 至 2025 年合并净利润分别为 40、50、60、55、50 万元，经营现金流为 '
              '44、30、未披露、负 5、58 万元。请画出净利润减经营现金流的图，哪年差距最大？')
    return Step(prompt, 'financial_analysis', dict(entity='合成 Y', unit='CNY', scope='consolidated', periods=periods))


CASES = {
    'markdown': [
        Step('用两句话解释潮汐。', reply=('月球和太阳对地球各处的引力差使海水发生周期性涨落。',
                                      '地球自转、海岸形状和海底地形会影响各地潮汐的时间和高度。')),
        Step('用小标题、粗体、两条列表、行内代码、代码块和小表格总结。', reply=(
            '## 潮汐怎样变化\n\n**潮差**是相邻高、低潮水位的差值。\n\n',
            '- 新月和满月前后，日月引潮作用叠加。\n- 上弦和下弦附近，作用部分抵消。\n\n',
            '用 `range_m` 记录以米为单位的潮差。\n\n```python\nrange_m = high_m - low_m\n```\n\n',
            '| 月相 | 常见现象 |\n| --- | --- |\n| 新月、满月 | 大潮 |\n| 上弦、下弦 | 小潮 |'))],
    'annual': [annual(False), annual(True)],
    'dcf': [dcf([100]*2), dcf([100]*5)],
    'valuation': [dcf([50, 55, 60, 65, 70], '悲观', '0.11', '0'),
                  dcf([70, 80, 90, 100, 110], '基准', '0.10', '0.02'),
                  dcf([90, 105, 120, 135, 150], '乐观', '0.09', '0.03')],
    'research': [draft(), Step('请重新打开合成公司的研究记录。', 'read_research',
                               dict(query='合成公司', display=True))],
    'portfolio': [
        Step('显示组合并隐藏金额。', 'portfolio_scenario', dict(kind='show'), ('P7-B0',)),
        Step('只让港股本币价格上涨 10%，汇率不动。', 'portfolio_scenario',
             dict(kind='apply', changes=[dict(targetRef='XHKG', factor='price',
                                               change='relative', value='0.10', unit='ratio')])),
        Step('结束思想实验。', 'portfolio_scenario', dict(kind='end')),
        Step('用本次附上的报价和汇率刷新。', 'portfolio_scenario', dict(kind='refresh'), ('B1-quotes', 'B1-fx'))
    ],
    'filing': [quarter('X'), quarter('X-revised')],
    'chart': [Step('按组展示合成资产和负债的占比图及表格，隐藏金额。', 'portfolio_scenario',
                   dict(kind='show'), ('allocation',))],
    'evidence': [Step('打开合成 X 的原表，逐项核对经营现金流。', 'read_financial_evidence', {}, ('X',))]
}


def model_script(steps):
    """Consume only foreground decisions. Never inspect the question or a private field to pick a tool."""
    queue = iter(steps)
    step = next(queue, None)

    def text(message):
        return [{'text': message}, {'finish': 'stop'}, {'done': True}]

    def decide(body):
        nonlocal step
        messages = body.get('messages', [])
        if messages and messages[-1].get('role') == 'tool':
            return text('合成模型回放。请在本机核对工具状态和结果。')
        if step is None:
            return text('本机合成回放已结束。')
        if step.reply:
            actions = []
            for part in step.reply:
                actions.extend([{'text': part}, {'delay': 0.2}])
            step = next(queue, None)
            return actions + [{'finish': 'stop'}, {'done': True}]
        advertised = {tool['function']['name'] for tool in body.get('tools', [])}
        if step.tool not in advertised:
            print('Tool not available:', step.tool, flush=True)
            return text('本轮没有提供所需工具，请检查对话权限和材料。')
        call = dict(index=0, id='call_'+uuid.uuid4().hex, type='function',
                    function=dict(name=step.tool, arguments=json.dumps(step.args, ensure_ascii=False)))
        print('Synthetic tool proposal:', step.tool, flush=True)
        step = next(queue, None)
        return [{'event': {'choices': [{'delta': {'tool_calls': [call]}}]}},
                {'event': {'choices': [{'delta': {}, 'finish_reason': 'tool_calls'}]}}, {'done': True}]
    return decide
