"""Offline regression for the Flash replay. No model, database or connector credentials."""
import hashlib
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

with tempfile.TemporaryDirectory() as temp:
    catalog=Path(temp)/'catalog.json'
    catalog.write_text('{}')
    with patch.dict(os.environ,LINKMIND_FLASH_CATALOG=str(catalog),LINKMIND_FLASH_BLIND=''):
        import connector_flash as flash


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
                        self.assertTrue({k for k,_ in r['proposals']} <= {k for k,_ in task['expected']})
                        self.assertEqual(bool(task['expected']),bool(r['proposals']))
                    if r['exact']:
                        self.assertCountEqual([k for k,_ in task['expected']],[k for k,_ in r['calls']])

    def test_equivalent_presentation_does_not_change_the_value(self):
        for actual in ('2027 年 3 月 6 日','2027/03/06','2027-3-6'):
            self.assertTrue(flash.contains_fact(actual,'2027-03-06'))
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
