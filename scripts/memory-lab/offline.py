"""Process boundary. No inherited credentials, demo DB, live-provider switch or downloads."""
import hashlib
import os
from pathlib import Path
import pwd
import secrets
import shutil
import socket
import subprocess
import sys
import time
from contextlib import contextmanager

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
HOST = "127.0.0.1"
# No wrapper bootstrapping. Require already installed binaries and cached Maven artifacts.
PATH = "/opt/homebrew/opt/postgresql@18/bin:/opt/homebrew/opt/openjdk/bin:/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin"


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def clean(home):
    return dict(HOME=str(home), PATH=PATH, TZ="Asia/Singapore", LANG="en_US.UTF-8",
                TMPDIR=str(home), LC_ALL="C", PYTHONUTF8="1")


def port():
    with socket.socket() as probe:
        probe.bind((HOST, 0))
        return probe.getsockname()[1]


@contextmanager
def child(command, env, home, name):
    log = home / (name + ".log")
    with log.open("wb") as stream:
        process = subprocess.Popen(command, env=env, cwd=home, stdout=stream, stderr=stream,
                                   stdin=subprocess.DEVNULL)
        try:
            yield process
        except BaseException:
            # These processes only see the synthetic workspace. Do not print their configuration.
            print(log.read_text(errors="replace")[-2400:], file=sys.stderr)
            raise
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=20)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()


@contextmanager
def database(home):
    env = clean(home)
    data = home / "postgres"
    password = home / "password"
    password.write_text(secrets.token_hex(24))
    user = "lab_" + secrets.token_hex(6)
    db_port = str(port())
    subprocess.run(["initdb", "-D", str(data), "-U", user, "--pwfile", str(password),
                    "--auth=scram-sha-256", "--encoding=UTF8", "--no-locale"],
                   cwd=home, env=env, stdout=subprocess.DEVNULL, check=True)
    env.update(PGHOST=HOST, PGPORT=db_port, PGUSER=user, PGPASSWORD=password.read_text(), PGDATABASE="postgres")
    password.unlink()
    with child(["postgres", "-D", str(data), "-h", HOST, "-p", db_port, "-k", str(home),
                "-c", "timezone=Asia/Singapore"], env, home, "postgres") as process:
        def sql(query):
            require(process.poll() is None, "Private PostgreSQL exited")
            return subprocess.check_output(["psql", "-XAtw", "-v", "ON_ERROR_STOP=1", "-c", query],
                                           text=True, env=env, cwd=home).strip()

        for _ in range(100):
            require(process.poll() is None, "Cannot start private PostgreSQL")
            if (data / "postmaster.pid").exists() and "ready" in (data / "postmaster.pid").read_text():
                break
            time.sleep(.1)
        require(Path(sql("show data_directory")).samefile(data), "Wrong database cluster")
        sql("create database linkmind_lab")
        env["PGDATABASE"] = "linkmind_lab"
        yield env, sql


def prepare_models(home, directory):
    if not directory:
        return {}
    source = Path(directory).resolve(strict=True)
    # Verify the four assets against the project's pinned hashes without running its installer.
    setup = (ROOT / "scripts/setup-memory-models.sh").read_text().splitlines()
    assets = [line.split() for line in setup if line.startswith("fetch ") and not line.startswith("fetch (")]
    require(len(assets) == 4, "Unknown model manifest")
    target = home / "models"
    for _, name, _, digest in assets:
        require(name in ("e5/tokenizer.json", "e5/model_quantized.onnx", "rerank/tokenizer.json",
                         "rerank/model_qint8_arm64.onnx"), "Unknown local asset")
        with (source / name).open("rb") as data:
            require(hashlib.file_digest(data, "sha256").hexdigest() == digest, "Wrong ONNX asset " + name)
        (target / name).parent.mkdir(parents=True, exist_ok=True)
        (target / name).symlink_to(source / name)
    (target / ".venv").symlink_to(source / ".venv", target_is_directory=True)
    shutil.copy(HERE / "meter.py", target / "inference.py")
    shutil.copy(ROOT / "scripts/memory-inference.py", target / "worker.py")
    versions = subprocess.check_output([str(target / ".venv/bin/python"), "-I", "-c",
        "from importlib.metadata import version;print(*(version(x) for x in ('numpy','onnxruntime','tokenizers')))"],
        cwd=home, env=clean(home), text=True).split()
    return dict(weights={name: digest for _, name, _, digest in assets},
                packages=dict(zip(("numpy", "onnxruntime", "tokenizers"), versions, strict=True)))


def build(home, db):
    cache = Path(pwd.getpwuid(os.getuid()).pw_dir) / ".m2"
    settings = home / "settings.xml"
    settings.write_text("<settings/>")
    env = clean(home)
    env.update(MAVEN_SKIP_RC="true", MAVEN_OPTS=f"-Duser.home={home} -Dfile.encoding=UTF-8",
               MEMORY_LAB=str(home), LAB_PORT=db["PGPORT"], LAB_USER=db["PGUSER"], LAB_PASSWORD=db["PGPASSWORD"])
    mvn = next((cache / "wrapper/dists/apache-maven-3.9.16").glob("*/bin/mvn"), "mvn")
    command = [str(mvn), "-o", "-q", "-s", str(settings), "-gs", str(settings),
               "-Dmaven.repo.local=" + str(cache / "repository"), "-Dtest=MemoryEvaluationLab",
               "-DargLine=-Djava.net.preferIPv4Stack=true -Duser.home=" + str(home), "clean", "package"]
    log = home / "build.log"
    with log.open("w") as stream:
        result = subprocess.run(command, env=env, cwd=ROOT / "backend", stdout=stream,
                                stderr=subprocess.STDOUT, timeout=600)
    details = log.read_text(errors="replace")
    if result.returncode or "Local memory inference unavailable" in details:
        print(details[-5000:], file=sys.stderr)
        raise RuntimeError("Offline build, test or inference failed")
    require((home / "observed.json").is_file(), "Evaluation did not run")
