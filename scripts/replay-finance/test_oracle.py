"""Oracle and corpus checks, deliberately not scored as product tests."""
from datetime import date
from decimal import Decimal as D
from fractions import Fraction as F
import unittest

from matrix import cases
from oracle import (DATA, annual_roots, alternative, archive, basis, check_grid, dcf, grid,
                    performance, quarter, rounded, rounds, visible)


class OracleTest(unittest.TestCase):
    def test_coverage(self):
        pairs = [(row['caseId'],row['variant']) for row in cases()]
        self.assertEqual(len(set(pairs)),len(pairs))
        self.assertGreaterEqual(len(pairs),455)
        self.assertEqual(4,len(DATA['portfolio']['utterances']))
        self.assertTrue(all(len(u)==4 for u in DATA['portfolio']['utterances']))

    def test_archived_receipts(self):
        archive()

    def test_unrounded_bridge_and_margin(self):
        bridge = DATA['bridge']
        offsets = bridge['excess'] + bridge['other'] - bridge['debt'] - bridge['minority']
        expected = [('217.91','377.65','595.57','5.26','63.4'),
                    ('333.97','870.84','1204.82','11.35','72.3'),
                    ('456.73','1673.57','2130.31','20.60','78.6')]
        for sample, display in zip(DATA['dcf'][:3],expected,strict=True):
            explicit, terminal, total = dcf(sample['fcff'],sample['wacc'],sample['growth'])
            value = (total+offsets)/bridge['shares']
            self.assertEqual(display,(*[rounded(v,2) for v in (explicit,terminal,total,value)],
                                      rounded(terminal/total*100,1)))
            self.assertEqual(1-F(bridge['quote'])/value>0,display==expected[-1])

    def test_grid_rejects_wrong_coordinates_and_last_digit(self):
        sample = DATA['dcf'][3]
        cells = [dict(wacc=D(rounded(r,2)),growth=D(rounded(g,2)),
                      pvExplicit=D(rounded(x,6)),pvTerminal=D(rounded(t,6)),value=D(rounded(v,6)))
                 for (r,g),(x,t,v) in grid(sample).items()]
        check_grid(sample,cells[::-1])
        for changed in [cells[:-1],cells[1:]+cells[-1:], [dict(cells[0],value=cells[0]['value']+D('0.000001'))]+cells[1:]]:
            with self.assertRaises(AssertionError):
                check_grid(sample,changed)

    def test_perpetuity_and_rounding(self):
        for n in (1,2,5,16,20):
            self.assertEqual(1000,dcf([100]*n,'0.10',0)[2])
        for values in [([],1,0),([1],'0.10','0.10'),([1],'0.08','0.11'),([-1],'0.1',0),([1],0,'-0.1')]:
            with self.assertRaises(ValueError):
                dcf(*values)
        self.assertEqual(['0.00','0.02','-0.02'],[rounded(F(i,200),2) for i in (1,3,-5)])
        self.assertEqual('1234.3333333333333333333333333333',rounded(F(3703,3),28))

    def test_public_provider_system_and_current_revocation(self):
        for view, expected in DATA['views'].items():
            for cutoff, value in zip(DATA['cutoffs'],expected,strict=True):
                with self.subTest(view=view,cutoff=cutoff):
                    self.assertEqual(value,visible(view,cutoff,DATA['versions']))
                    self.assertIsNone(visible(view,cutoff,DATA['versions'],allowed=False))
        a,b = DATA['versions']
        self.assertEqual(120,visible('provider',40,[a,dict(b,sourceAvailableAt=None)]))
        self.assertIsNone(visible('public',40,[a,dict(b,withdrawn=True)]))
        self.assertIsNone(visible('system',39,[dict(a,publishedAt=None)]))
        private = [dict(b,private=True,confirmedAt=42)]
        for view in ('public','provider'):
            self.assertIsNone(visible(view,50,private))
        self.assertIsNone(visible('system',41,private))
        self.assertEqual(100,visible('system',42,private))

    def test_four_rounds_and_scale_invariance(self):
        base, scaled = rounds(), rounds(7)
        self.assertEqual(['1900.00','1990.00','1900.00','1928.20'],[rounded(x['net'],2) for x in base])
        self.assertEqual(['0.4737','0.4975','0.4737','0.4814'],[x['hk'] for x in base])
        self.assertEqual(['0.0000','0.0474','0.0000','0.0148'],[x['change'] for x in base])
        for a,b in zip(base,scaled,strict=True):
            self.assertEqual(dict(a,net=a['net']*7),b)
        self.assertEqual(F('2021.02'),sum(basis(1,price='.1')))
        self.assertEqual(2089,sum(basis(0,price='.21')))
        self.assertEqual(basis(0,price='.1'),basis(0,fx='.1'))
        self.assertEqual(F('374.5'),alternative())
        self.assertEqual(800,F(1000)/F('1.25'))

    def test_comparability_and_withdrawal(self):
        a,b,c,d = DATA['filings']['rows']
        self.assertEqual([40000,30000,None],[quarter(a,row) for row in (b,c,d)])
        self.assertIsNone(quarter(a,c,allowed=False))
        self.assertIsNone(quarter(a,dict(b,basis='instant')))
        self.assertIsNone(quarter(a,dict(b,end='2026-09-30')))
        self.assertIsNone(quarter(None,b))

    def test_historical_equivalents_in_reported_units(self):
        self.assertEqual(-691,26-651-46-20)
        self.assertEqual(860,169-(-691))
        for half, nine, expected in [((60216851,25072772),(61625487,42167472),(1408636,17094700,-15686064)),
                                      ((58687066,20212919),(80660430,30087780),(21973364,9874861,12098503))]:
            cash, capex = [b-a for a,b in zip(half,nine)]
            self.assertEqual(expected,(cash,capex,cash-capex))
        self.assertEqual(['88.67','95.50'],[rounded(F(61625487*100,n),2) for n in (69498453,64530063)])
        self.assertEqual(52,(date(2026,9,26)-date(2025,9,27)).days//7)
        self.assertEqual(53,(date(2028,9,30)-date(2027,9,25)).days//7)

    def test_dilution_and_capital(self):
        b = DATA['bank']
        before = b['opening'] + b['profit']
        self.assertEqual(108,before-b['dividend'])
        self.assertEqual(2,b['profit']-b['opening']*F(b['cost']))
        self.assertEqual(2,before-b['floor'])
        self.assertEqual(111,before-b['dividend']+b['oci']+b['issued']-b['buyback'])
        d = {key:F(value) for key,value in DATA['dilution'].items() if key != 'conversionEffective'}
        shares = d['issued']-d['treasury']
        self.assertEqual(F('8.4'),(d['assetsNetOfOtherClaims']-d['convertibleDebt'])/shares)
        self.assertEqual(F('7.68'),d['assetsNetOfOtherClaims']/(shares+d['onConversion']))
        self.assertEqual([10,F('2.5')],[5*d[name] for name in ['adrBefore','adrAfter']])
        self.assertEqual(100,60+0+40)
        self.assertEqual(80,100+20-30-10)
        self.assertEqual(80,110-30)

    def test_returns_are_not_compounded_across_concurrent_positions(self):
        self.assertEqual(100,50*F('1.1')+50*F('0.9'))
        self.assertNotEqual(100,100*F('1.1')*F('0.9'))
        twr, (mwr,) = performance()
        self.assertEqual(twr,F('-0.01'))
        self.assertEqual('-3.92',rounded(mwr*100,2))
        self.assertLess(abs(-100-110/(1+mwr)+198/(1+mwr)**2),D('1e-24'))
        self.assertEqual([D('.1'),D('.2')],annual_roots(DATA['performance']['twoRoots']))
        self.assertEqual([],annual_roots(DATA['performance']['noRoot']))


if __name__ == '__main__':
    unittest.main()
