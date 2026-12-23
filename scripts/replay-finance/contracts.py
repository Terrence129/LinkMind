"""Read-only contract replay. Compile into a private temporary directory, never into the app."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
from tempfile import TemporaryDirectory
from xml.etree import ElementTree

from database import TARGET, clean_env
from audit import hidden_pair, safe_text, unique
from fixtures import probes
from matrix import ROOT, HERE

# Only these immutable, reviewed slices are used before integration. No git checkout, tools, mocks or services.
SLICES = {
    '034a876': ('finance/data/instrument/Subject','finance/data/source/KnowledgeView',
                'finance/data/source/InformationTime','finance/data/evidence/Fact','finance/data/evidence/FactRef',
                'finance/data/evidence/Quality'),
    '6d003fb': ('finance/input/PrivateInput','finance/input/PrivateImport','finance/result/PortfolioProjection',
                *('finance/portfolio/'+c for c in ('Portfolio','PortfolioValuation','PortfolioScenario',
                                                   'PortfolioPerformance','PortfolioExposure')),
                *('finance/calculation/'+c for c in ('Accounting','CalcInput','CalcResult','Calculations','Operand',
                                                     'Sector','ShareBridge','Valuation','ValuationDcf','VerifiedFacts'))),
    'daac8ec': ('conversation/result/ResultLink','conversation/result/Projection','conversation/result/ResultPlan',
                'conversation/result/Command','conversation/result/ResultRequest',
                'conversation/result/ResultValues','conversation/result/ResultProvider'),
    '48e0300': ('conversation/work/WorkSchedule','conversation/work/ObservationCondition','conversation/work/ObservationSpec')
}
JAVA = 'backend/src/main/java/com/linkmind/'
RESOURCES = 'backend/src/test/resources/'


def read(path, commit):
    if commit:
        return subprocess.check_output(['git','show',commit+':'+path],cwd=ROOT)
    return (ROOT/path).read_bytes()


def run(snapshots):
    reports = [TARGET/f'surefire-reports/TEST-com.linkmind.finance.{name}.xml'
               for name in ('FinancialAnalysisTest','FinanceReplayTest','FinancialAnalysisDatabaseTest')]
    report = max((p for p in reports if p.is_file()),key=lambda p:p.stat().st_mtime_ns,default=None)
    if report is None:
        raise SystemExit('Missing local build. Run the reviewed Maven tests first (database.py).')
    classpath = ElementTree.parse(report).find('.//property[@name="java.class.path"]').get('value')
    if str(TARGET/'classes') not in classpath.split(os.pathsep):
        raise SystemExit('Report is from a different worktree')
    projection = json.loads(read(RESOURCES+'com/linkmind/conversation/result/projection.json',
                                 'daac8ec' if snapshots else None))
    fact = json.loads(read(RESOURCES+'finance/data/valid.json','034a876' if snapshots else None))['fact']
    with TemporaryDirectory(prefix='qa-contracts-',dir=TARGET) as tmp:
        tmp = Path(tmp)
        files = sorted(HERE.glob('*Probe.java'))
        if snapshots:
            print('Pre-integration contracts only:', *SLICES, flush=True)
            for revision, names in SLICES.items():
                for name in names:
                    target = tmp/(name+'.java')
                    target.parent.mkdir(parents=True,exist_ok=True)
                    target.write_bytes(read(JAVA+name+'.java',revision))
                    files.append(target)
        else:
            print('Current compiled contracts. Rebuild after any source change.', flush=True)
        subprocess.run(['javac','-proc:none','--release','21','-cp',classpath,'-d',tmp,*files],
                       check=True,cwd=tmp,env=clean_env())
        payload = json.dumps(probes(projection,fact)).encode()
        actual = subprocess.check_output(['java','-cp',str(tmp)+os.pathsep+classpath,
                                          'com.linkmind.finance.input.ContractProbe'],
                                         input=payload,cwd=tmp,env=clean_env())
        wire=json.loads(actual,object_pairs_hook=unique)
        hidden_pair(wire['views'])
        if len(wire['outputs'])!=4:
            raise SystemExit('Missing export')
        for view,output in zip(wire['views']['P7'],wire['outputs'],strict=True):
            safe_text(output['plain'])
            if re.sub(r'\\([^\w\s]|_)',r'\1',output['markdown'])!=output['plain']:
                raise SystemExit('Export diverges from the text view')
            if view['summaryMarkdown'] not in output['plain']:
                raise SystemExit('Export omits the summary')
        print('P7/P8 hidden DTO and text/Markdown exports passed (component tests only).')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--snapshots',action='store_true',help='pre-integration committed contracts only')
    try:
        run(parser.parse_args().snapshots)
    except subprocess.CalledProcessError as failure:
        raise SystemExit(f'{failure.cmd[0]} exited {failure.returncode}') from None
