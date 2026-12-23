"""Negative controls for the measurement scripts. These traces provide no evidence about a browser."""
from base64 import b64encode
from contextlib import redirect_stdout
from copy import deepcopy
import io
import json
from pathlib import Path
import subprocess
import sys
import unittest

from audit import MARKERS, Rejected, devices, perf, safe_text, scan, unique


class Audits(unittest.TestCase):
    def test_detects_encoded_markers(self):
        for marker in MARKERS:
            for value in (marker.upper(),'-'.join(marker),b64encode(marker.encode()).decode().rstrip('='),
                          ''.join('\\u%04x'%ord(c) for c in marker),''.join('&#%d;'%ord(c) for c in marker),
                          ''.join('%%%02x'%ord(c) for c in marker),''.join(chr(ord(c)+65248) for c in marker)):
                with self.assertRaises(Rejected):
                    scan(value)

    def test_no_echo_on_rejection(self):
        value=' '.join(MARKERS)
        result=subprocess.run([sys.executable,'-B',Path(__file__).with_name('audit.py'),'markers'],
                              text=True,input=value,capture_output=True)
        self.assertNotEqual(0,result.returncode)
        self.assertEqual('',result.stdout)
        self.assertEqual('REJECTED private marker\n',result.stderr)

    def test_text(self):
        safe_text('第2版，港股 +10.00%，港股 49.75%，组合 +4.74%。基准2026-06-10 10:00:00 +08:00。')
        for value in ('1,900.00','１，０００','股数 10','v1990','49.749%','CNY ２８．２','%31%39%30%30',
                      '[x](https://fixture.invalid)','a0c82217-779a-4166-889a-594eda036804','&lt;img&gt;',
                      'file:///x','privateInputRef'):
            with self.assertRaises(Rejected):
                safe_text(value)

    def test_duplicate_key(self):
        with self.assertRaises(Rejected):
            json.loads('{"rev":1,"rev":2}',object_pairs_hook=unique)

    def test_perf(self):
        trace=dict(device='synthetic',browser='runner',points=2,coldMs=123,bundleDeltaBytes=4321,
                   listenersAfterSwitch=0,samples=[dict(feedbackMs=i,paintMs=i*10) for i in range(1,31)],
                   requests=dict(model=0,source=0,outstanding=1,pending=1,duplicate=0,hiddenPolls=0))
        with redirect_stdout(io.StringIO()) as out:
            perf(trace)
            self.assertIn('feedbackMs n=30 p50=15 p95=29',out.getvalue())
            self.assertIn('paintMs n=30 p50=150 p95=290',out.getvalue())
            for key in trace['requests']:
                bad=deepcopy(trace)
                bad['requests'][key]+=1
                with self.assertRaises(Rejected):
                    perf(bad)
            with self.assertRaises(Rejected):
                perf(dict(trace,samples=trace['samples'][:-1]))
            with self.assertRaises(Rejected):
                perf(dict(trace,listenersAfterSwitch=1))
            for key,value in [('paintMs',301),('feedbackMs',101),('feedbackMs',-1),('paintMs',float('nan'))]:
                bad=deepcopy(trace)
                for sample in bad['samples'][-2:]:
                    sample[key]=value
                with self.assertRaises(Rejected):
                    perf(bad)

    def test_synthetic_timing_requires_consistent_summary(self):
        capture=dict(device='synthetic',browser='runner',coldChartRows=10,coldMs=830,chartGzipBytes=1234,
                     observersAfterRemoval=0,warmTableRows=2,previewRequests=30,peak=1,feedbackMs=[15,29],paintMs=[150,290],
                     samples=[dict(feedbackMs=i,paintMs=i*10) for i in range(1,31)])
        with redirect_stdout(io.StringIO()):
            perf(capture,True)
            for key,value in [('feedbackMs',[15,15]),('paintMs',[150,288]),('peak',2),('previewRequests',29)]:
                with self.assertRaises(Rejected):
                    perf(dict(capture,**{key:value}),True)
            with self.assertRaises(Rejected):
                perf(capture)

    def test_devices(self):
        def event(at,action,visible=False,device='A',**kw):
            return dict(atMs=at,device=device,action=action,visible=visible,**kw)
        def check(events):
            with redirect_stdout(io.StringIO()):
                devices(dict(contexts=dict(A='first',B='second'),hardware='two-context',events=events))
        reveal=event(500,'reveal',True,requestStartMs=100,validForMs=15000,expiresInMs=18000)
        start=[reveal,event(600,'hide',device='B'),event(700,'read',True,authorized=False),
               event(750,'write',True,authorized=False)]
        check(start+[event(15100,'clear'),event(15200,'late')])
        clear=[event(1000,'invalidated'),event(1050,'late')]
        for change in ('revoke','hide','end'):
            check([reveal,event(600,change,device='B'),*start[2:],*clear])
        for bad in [start,start+[event(15101,'clear')],[dict(reveal,expiresInMs=400),*start[1:],*clear],
                    [*start,event(800,'freeze'),event(820,'poll')],[*start,event(800,'resume',True)],
                    [*start,event(810,'failedCheck',True)],[*start,event(780,'offline'),event(790,'late',True)],
                    [*start,*clear,event(1100,'late',True)],[*start,event(755,'back',True)],
                    [*start,dict(reveal,atMs=790),*clear],[*start,event(850,'observe',True,'B'),*clear],
                    [*start[:2],dict(start[2],authorized=True),start[3],*clear]]:
            with self.assertRaises(Rejected):
                check(bad)


if __name__=='__main__':
    unittest.main()
