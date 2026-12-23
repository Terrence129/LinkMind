"""Print one pending record per case variant. No model calls and no pass by default."""
import csv
import hashlib
import json
from pathlib import Path
import subprocess
import sys

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
BASE = '0d2b28f49b3e27cd85c517edbd41434f35b6c232'
INPUT = HERE / 'inputs.json'
CASES = HERE / 'cases.tsv'
COUNTS = dict(P=6, A=16, D=10, F=11, W=7, UI=10, R=2, I=3, N=2)


def cases():
    with CASES.open(encoding='utf8') as file:
        reader = csv.reader(file, delimiter='\t')
        next(reader)
        expected = {f'{group}{i}' for group, n in COUNTS.items() for i in range(1, n+1)} | {'P0'}
        for key, owners, names, action, criteria in reader:
            expected.remove(key)
            variants = names.split(',')
            if not all([owners, action, criteria, *variants]) or len(set(variants)) != len(variants):
                raise ValueError(key)
            for variant in variants:
                yield dict(caseId=key, variant=variant, owners=owners, input=action, expected=criteria)
        if expected:
            raise ValueError(sorted(expected))


def main(args):
    subprocess.run(['git', 'merge-base', '--is-ancestor', BASE, 'HEAD'], cwd=ROOT, check=True)
    commit = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip()
    digest = hashlib.sha256(INPUT.read_bytes() + CASES.read_bytes() + (HERE/'challenges.json').read_bytes()).hexdigest()
    rows = list(cases())
    groups = {r['caseId'] for r in rows}
    if not args:
        print(f'{commit} / {digest}\n{len(groups)} cases, {len(rows)} variants. All pending.')
        return
    if args != ['--all'] and set(args) - groups:
        raise SystemExit('Use --all or case IDs, e.g. P1 A13 F11 UI9')
    for row in rows:
        if args == ['--all'] or row['caseId'] in args:
            print(json.dumps(dict(**row, commit=commit, fixture=digest, state='pending',
                                  model=None, provider=None, protocol=None, permissions=None, clock=None,
                                  actual=None, requestSummary=None, receiptSummary=None, database=None,
                                  visual=None, cost=None, latencyMs=None, gaps=None), ensure_ascii=False))


if __name__ == '__main__':
    main(sys.argv[1:])
