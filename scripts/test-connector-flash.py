"""Offline regression for the Flash replay. No model, database or connector credentials."""
import hashlib
import json
import os
import runpy
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

with tempfile.TemporaryDirectory() as temp:
    catalog=Path(temp)/'catalog.json'
    catalog.write_text('{}')
    with patch.dict(os.environ,LINKMIND_FLASH_CATALOG=str(catalog),LINKMIND_FLASH_BLIND=''):
        import connector_flash as flash
        from connector_scoring import NAV, SNAPSHOT


class FlashScoring(unittest.TestCase):
    def test_frozen_reports_cover_their_original_questions(self):
        reports=Path(__file__).resolve().parents[1]/'docs/connector/selection/turns'
        for file in reports.glob('*.json'):
            run=json.loads(file.read_text())
            if 'suite' not in run:continue
            with self.subTest(run=file.name):
                source=(file.parent/run['suite']).read_bytes()
                self.assertEqual(hashlib.sha256(source).hexdigest(),run['sha256'])
                tasks=[t for t in json.loads(source)['tasks'] for _ in t['queries']]
                self.assertEqual(list(range(len(tasks))),[r['case'] for r in run['cases']])
                for task,r in zip(tasks,run['cases']):
                    if 'covered' not in r:continue
                    answer=r['answer']
                    self.assertEqual(r['covered'],bool(answer)
                            and all(flash.contains_fact(answer,f) for f in task['facts'])
                            and not any(flash.contains_fact(answer,f) for f in task.get('forbidden',[])))
                    if r['selected']:
                        targets={k for k,_ in task['expected']}
                        self.assertTrue({k if k in targets else flash.equivalent(k,p)[0] for k,p in r['proposals']} <= targets)
                        self.assertEqual(bool(task['expected']),bool(r['proposals']))
                    if r['exact']:
                        targets=[k for k,_ in task['expected']]
                        self.assertCountEqual(targets,[k if k in targets else flash.equivalent(k,p)[0] for k,p in r['calls']])

    def test_gate_rejects_partial_rounds_and_cross_account_reads(self):
        score=runpy.run_path(str(Path(__file__).with_name('score-connector-flash.py')))
        turns=Path(__file__).resolve().parents[1]/'docs/connector/selection/turns'
        reports=sorted(turns.glob('stable-paired-*.json'))
        self.assertEqual(6,len(reports))
        with patch('builtins.print'):
            self.assertTrue(score['check_rounds'](reports))
            with self.assertRaises(ValueError): score['check_rounds'](reports[:-1])
            with self.assertRaises(ValueError): score['check_rounds'](reports+[reports[0]])
            rows=list(score['load'](reports[0]))+list(score['load'](reports[3]))
            rows[0][1]['wrong_account']=True
            self.assertFalse(score['gate'](rows))

    def test_financial_receipts_match_independent_calculations(self):
        turns=Path(__file__).resolve().parents[1]/'docs/connector/selection/turns'
        reports=sorted(turns.glob('finance-*.json'))
        self.assertEqual(6,len(reports))
        for path in reports:
            for row in json.loads(path.read_text())['cases']:
                with self.subTest(file=path.name,case=row['case']):
                    self.assertEqual('COMPLETED',row['state'])
                    result,=row['calculations']
                    statements=result.get('statements',{})
                    if 'filing' in path.name:
                        self.assertFalse(row['calls'])
                        self.assertEqual({'revenue':7448252861,'operatingCash':2872108240},
                                statements['2025-12-31']['singleQuarter'])
                    elif row['case'] in (0,1):
                        self.assertEqual(2,len(result['sources']))
                        for date,ratio,gap in [('2025-12-31',0.5,55),('2024-12-31',1.2,-16)]:
                            period=statements[date]
                            for key in ['operatingCash','netIncome']:
                                ref=period['inputs'][key]['reference']
                                self.assertIn(ref.split('#')[0],result['sources'])
                            self.assertEqual(ratio,period['operatingCashToNetIncome'])
                            self.assertEqual(gap,period['netIncomeMinusOperatingCash'])
                    else:
                        self.assertFalse(row['calls'])
                        if row['case']==2:
                            self.assertEqual({'netIncome':15,'operatingCash':4},statements['2025-06-30']['singleQuarter'])
                        elif row['case']==3:
                            values=result['enterpriseValues']
                            self.assertEqual(9,len(values))
                            self.assertEqual(1000,values[0]['value'])
                            for v in values:
                                w,g=v['wacc'],v['growth']
                                pv=100/(1+w)+(100+100*(1+g)/(w-g))/(1+w)**2
                                self.assertAlmostEqual(pv,v['value'],places=5)
                        else:
                            self.assertEqual(-2,statements['2025-12-31']['balanceResidual'])
                            self.assertEqual(3,statements['2025-12-31']['cashResidual'])

    def test_equivalent_presentation_does_not_change_the_value(self):
        for actual in ('2027 年 3 月 6 日','2027/03/06','2027-3-6'):
            self.assertTrue(flash.contains_fact(actual,'2027-03-06'))
        self.assertTrue(flash.contains_fact('1,000.00 万元',1000))
        for invalid in ('1000.01','1000.00%','-1000.00','21000.00'):
            self.assertFalse(flash.contains_fact(invalid,1000))
        self.assertTrue(flash.contains_fact('金额 21,530.45 元',21530.45))
        self.assertTrue(flash.contains_fact('变化幅度 −3.4%', '-3.4%'))
        for actual in ('143.21', '43.2101', '−43.21', '43.21%', '43.21 %', '0.43.21'):
            self.assertFalse(flash.contains_fact(actual,43.21),actual)
        self.assertFalse(flash.contains_fact('2027 年 3 月 16 日','2027-03-06'))
        self.assertFalse(flash.contains_fact('南山路','南杉路'))

    def test_fixture_is_scoped_to_actual_account_and_arguments(self):
        key={'identifier':'X-27'}
        rows=[['left_read',key,{'quantity':31}],['right_read',key,{'quantity':57}]]
        with patch.multiple(flash,suite={'records':rows},calls=[],batches=[]):
            self.assertEqual({'quantity':31},flash.business('left_read',key)['data'])
            self.assertEqual({'quantity':57},flash.business('right_read',key)['data'])
            self.assertIsNone(flash.business('left_read',{'identifier':'X-28'})['data'])
            self.assertIsNone(flash.business('left_read',dict(key,offset=1))['data'])
            self.assertEqual(4,len(flash.calls))

    def test_equivalent_latest_nav_preserves_identity_range_and_scope(self):
        wanted=[(SNAPSHOT,dict(thscodes='510300.SH'))]
        for nav in ({},{'nav_type':'unit'},{'nav_type':'unit,adj'}):
            self.assertTrue(flash.matches([(NAV,dict(thscode='510300.SH',**nav))],wanted))
        for invalid in (dict(thscode='510300.OF'),dict(thscode='510300.SH',nav_type='adj'),
                        dict(thscode='510300.SH',range='week'),dict(thscode='510300.SH,510300.OF')):
            self.assertFalse(flash.matches([(NAV,invalid)],wanted))
        self.assertFalse(flash.matches(wanted+[(NAV,dict(thscode='510300.SH'))],wanted))
        data={'nav':3.57}
        records=[[*wanted[0],data]]
        with patch.multiple(flash,suite={'records':records},calls=[],batches=[]):
            self.assertEqual(data,flash.business(NAV,dict(thscode='510300.SH'))['data'])
            self.assertIsNone(flash.business(NAV,dict(thscode='510300.SH',nav_type='adj'))['data'])

    def test_latest_daily_window_must_cover_the_record(self):
        date=1797350400000
        target=[('prices',dict(thscode='X'))]
        with patch.object(flash,'suite',{'records':[],'latestDaily':{'prices':date}}):
            for start,end,valid in ((date-86400000,date,True),(date+1,date+2,False),
                                     (date//1000,date//1000,False),(date-1,None,False),(0,date,False)):
                self.assertEqual(valid,flash.matches([('prices',dict(thscode='X',start=start,end=end))],target))

    def test_recovery_cannot_erase_first_proposal(self):
        def reply(identity):
            args=json.dumps({'id':identity,'arguments':'{}'})
            delta={'tool_calls':[{'index':0,'function':{'name':'connector_call','arguments':args}}]}
            return {'_reply':'data: '+json.dumps({'choices':[{'delta':delta}]})}
        with patch.object(flash,'requests',[reply('unknown'),reply('known')]):
            first=flash.first_proposals({'known':'right_read'})
            self.assertEqual('INVALID',first[0][0])
            self.assertFalse(flash.matches(first,[('right_read',{})]))
            self.assertFalse(flash.matches(first,[]))

    def test_first_batch_may_be_partial_but_not_extra_or_duplicate(self):
        target=[('left_read',{'identifier':'X'}),('right_read',{'identifier':'Y'})]
        self.assertTrue(flash.matches(target[:1],target))
        self.assertFalse(flash.matches(target[:1]*2,target))
        self.assertFalse(flash.matches(target,target[:1]))
        self.assertFalse(flash.matches([('left_read',{'identifier':'Y'})],target))


if __name__=='__main__':
    unittest.main()
