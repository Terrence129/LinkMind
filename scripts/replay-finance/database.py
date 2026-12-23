"""Run only reviewed tests in a throwaway PostgreSQL cluster. No existing endpoint is accepted."""
import argparse
from contextlib import contextmanager
import json
import os
from pathlib import Path
import secrets
import signal
import socket
import subprocess
from tempfile import TemporaryDirectory
import time
import uuid

from matrix import ROOT
from oracle import v1_vectors

BACKEND = ROOT / 'backend'
TARGET = BACKEND / 'target'
# WechatHostTest uses a hard-coded port. Never enable the concurrency flag for the entire suite.
REGRESSION = ('InputGuardDatabaseTest','AccountDatabaseTest','ChannelConcurrencyDatabaseTest',
              'MemoryStoreTest','FinancialAnalysisTest','WorkScheduleTest','ReadReceiptBatchTest')


def clean_env():
    return {k:os.environ[k] for k in ('PATH','HOME','LANG','TMPDIR','JAVA_HOME') if k in os.environ}


@contextmanager
def cluster():
    env = clean_env()
    bindir = Path(subprocess.check_output(['pg_config','--bindir'],text=True,env=env).strip())
    with socket.socket() as sock:
        sock.bind(('127.0.0.1',0))
        port = str(sock.getsockname()[1])
    if int(port) < 1024 or port == '5432':
        raise RuntimeError('Refuse default or reserved port')
    run = uuid.uuid4().hex
    user = 'finance_qa_' + run
    password = secrets.token_urlsafe(32)
    TARGET.mkdir(exist_ok=True)
    with TemporaryDirectory(prefix='finance-', dir=TARGET) as temp:
        path = Path(temp).resolve()
        data = path/'pg'
        with (path/'postgres.log').open('w') as log:
            subprocess.run([bindir/'initdb', '-D', data, '-U', user, '-A', 'scram-sha-256',
                            '--pwfile=/dev/stdin', '--no-locale', '--encoding=UTF8', '--no-sync'],
                           text=True,input=password+'\n',env=env,check=True,stdout=log)
            db = subprocess.Popen([bindir/'postgres','-D',data,'-k','','-h','127.0.0.1','-p',port,
                                   '-c','cluster_name='+user,'-c','log_statement=none',
                                   '-c','log_min_error_statement=panic'],env=env,stdout=log,stderr=log)
            try:
                pidfile = data/'postmaster.pid'
                for _ in range(200):
                    if db.poll() is not None:
                        raise RuntimeError('Temporary PostgreSQL failed to start')
                    fields = pidfile.read_text().splitlines() if pidfile.exists() else []
                    if len(fields)>=8 and fields[7].strip() == 'ready':
                        if fields[:2] != [str(db.pid),str(data)] or fields[3] != port or fields[5] != '127.0.0.1':
                            raise RuntimeError('Unexpected PostgreSQL process')
                        break
                    time.sleep(.05)
                else:
                    raise TimeoutError('PostgreSQL startup')
                def sql(statement):
                    return subprocess.check_output([bindir/'psql','-XAtw','-v','ON_ERROR_STOP=1','-h','127.0.0.1',
                            '-p',port,'-U',user,'-d','postgres','-c',statement],text=True,
                            env=dict(env,PGPASSWORD=password,PGCONNECT_TIMEOUT='3')).strip()
                if sql("SELECT current_setting('cluster_name') || '/' || inet_server_port()") != user+'/'+port:
                    raise RuntimeError('Unexpected cluster')
                sql('CREATE DATABASE linkmind_demo')
                print(f'Isolated PostgreSQL {sql("SHOW server_version")} on 127.0.0.1:{port}, run {run}',flush=True)
                yield dict(env,LINKMIND_DB_PORT=port,LINKMIND_DB_USER=user,LINKMIND_DB_PASSWORD=password,
                           LINKMIND_MEMORY_TEST_SCHEMA='memory_test_'+run,LINKMIND_FINANCE_QA_RUN=run)
            finally:
                if db.poll() is None:
                    db.send_signal(signal.SIGINT)
                    try:
                        db.wait(timeout=20)
                    except subprocess.TimeoutExpired:
                        db.kill()
                        db.wait()


def run_tests(regression):
    with cluster() as env:
        if regression:
            env.update(LINKMIND_MEMORY_DATABASE_TESTS='1',LINKMIND_ACCOUNT_TESTS='1',LINKMIND_CONCURRENCY_TESTS='1')
        vectors = TARGET / ('qa-'+env['LINKMIND_FINANCE_QA_RUN']+'.json')
        # Only independent DCF vectors. Never write private inputs or transport traces to reports.
        with vectors.open('x') as file:
            json.dump(list(v1_vectors()), file)
        tests = REGRESSION if regression else ('FinanceReplayTest',)
        try:
            subprocess.run(['mvn','-o','-B','-ntp','-Dtest='+','.join(tests),'test'],cwd=BACKEND,env=env,check=True)
        finally:
            vectors.unlink(missing_ok=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--regression',action='store_true',help='Run the existing DB/finance regression whitelist only')
    run_tests(parser.parse_args().regression)
