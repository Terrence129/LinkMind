#!/usr/bin/env python3
"""Run the built app with a disposable PostgreSQL cluster and no account credentials."""
import argparse
import json
import os
import secrets
import shutil
import signal
import sys
import socket
import subprocess
import tempfile
import time
from contextlib import ExitStack, contextmanager
from http.client import HTTPConnection
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
FRONT = ROOT / "frontend"
JAR = ROOT / "backend/target/linkmind-backend-0.0.1-SNAPSHOT.jar"
VITE = FRONT / "node_modules/vite/bin/vite.js"
HOST = "127.0.0.1"


def free_ports():
    with ExitStack() as stack:
        ports = []
        for _ in range(3):
            sock = stack.enter_context(socket.socket())
            sock.bind((HOST, 0))
            ports.append(str(sock.getsockname()[1]))
        return ports


def environment(home):
    # No inherited model, channel, JDBC, Spring, proxy or package-manager settings.
    env = {k: os.environ[k] for k in ("PATH", "SystemRoot", "WINDIR", "ComSpec", "PATHEXT",
                                     "JAVA_HOME", "LANG") if k in os.environ}
    env.update(dict.fromkeys(("HOME", "USERPROFILE", "APPDATA", "LOCALAPPDATA",
                              "TMPDIR", "TMP", "TEMP"), str(home)))
    return env


@contextmanager
def database(home, env, port):
    data = home / "data"
    password = secrets.token_hex(24)
    db = dict(env, PGHOST=HOST, PGPORT=port, PGUSER="bootstrap", PGPASSWORD=secrets.token_hex(24))

    def run(*args, sql=None):
        subprocess.run(args, cwd=home, env=db, input=sql, text=True,
                       stdout=subprocess.DEVNULL, check=True)

    pwfile = home / "bootstrap"
    pwfile.write_text(db["PGPASSWORD"] + "\n", encoding="ascii")
    run("initdb", "-D", data, "-U", db["PGUSER"], "-A", "scram-sha-256", "-E", "UTF8",
        "--locale=C", "--pwfile", pwfile)
    pwfile.unlink()
    with (data / "postgresql.conf").open("a", encoding="ascii") as config:
        config.write(f"\nlisten_addresses = '{HOST}'\nport = {port}\nunix_socket_directories = ''\n")
    control = ["pg_ctl", "-D", data, "-w"]
    try:
        run(*control, "-l", home / "postgres.log", "start")
        psql = ["psql", "-X", "-w", "-v", "ON_ERROR_STOP=1"]
        run(*psql, "-d", "postgres", sql=f"CREATE ROLE demo LOGIN PASSWORD '{password}';\n"
                                         "CREATE DATABASE sandbox OWNER demo;\n")
        run(*psql, "-d", "sandbox", sql="CREATE EXTENSION vector;\n")
        yield dict(env, LINKMIND_DB_PORT=port, LINKMIND_DB_USER="demo",
                   LINKMIND_DB_PASSWORD=password, LINKMIND_DB_NAME="sandbox")
    finally:
        if (data / "postmaster.pid").exists():
            try:
                run(*control, "-t", "20", "-m", "fast", "stop")
            except subprocess.CalledProcessError:
                if (data / "postmaster.pid").exists():
                    run(*control, "-t", "20", "-m", "immediate", "stop")


@contextmanager
def child(home, env, *command):
    with subprocess.Popen(command, cwd=home, env=env, stdin=subprocess.DEVNULL) as process:
        try:
            yield process
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    process.kill()


def request(port, path, body=None):
    connection = HTTPConnection(HOST, int(port), timeout=90 if body else 2)
    try:
        headers = {"Origin": f"http://{HOST}:{port}", "Content-Type": "application/json"}
        connection.request("POST" if body else "GET", path, json.dumps(body) if body else None, headers)
        response = connection.getresponse()
        return response.status, response.read()
    finally:
        connection.close()


def preview(home, check):
    db, api, web = free_ports()
    origin = f"http://{HOST}:{web}"
    env = dict(environment(home), LINKMIND_HTTP_PORT=api, LINKMIND_WEB_ORIGIN=origin)
    print("Starting a temporary database, backend and frontend...", flush=True)
    with ExitStack() as stack:
        server = stack.enter_context(database(home, env, db))
        backend = stack.enter_context(child(home, server, "java", f"-Duser.home={home}", "-jar", JAR,
                                            "--linkmind.memory.dreaming-enabled=false",
                                            "--spring.main.banner-mode=off", "--logging.level.root=ERROR"))
        browser = stack.enter_context(child(home, env, "node", VITE, "preview", FRONT,
                                            "--host", HOST, "--port", web, "--strictPort", "--logLevel", "error"))
        for _ in range(180):
            if backend.poll() is not None or browser.poll() is not None:
                raise SystemExit("A preview service exited during startup.")
            try:
                if request(api, "/api/health")[0] == 200 and request(web, "/api/health")[0] == 200:
                    break
            except OSError:
                pass
            time.sleep(0.5)
        else:
            raise SystemExit("Database or proxy not ready. Check PostgreSQL and pgvector.")
        if check:
            if request(web, "/")[0] != 200 or request(web, "/api/session")[0] != 401:
                raise SystemExit("Unexpected frontend or anonymous session response.")
            account = dict(username="preview", password=secrets.token_hex(16))
            if request(web, "/api/session/register", account)[0] != 201:
                raise SystemExit("Registration failed. Check database migration messages.")
            print("Passed frontend, health, anonymous session and registration.")
            return
        print(f"Open {origin} in a private window. Use synthetic data. Ctrl+C discards this session.", flush=True)
        while backend.poll() is None and browser.poll() is None:
            time.sleep(0.5)
        raise SystemExit("A preview service stopped.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="register a temporary user and exit")
    args = parser.parse_args()
    if not all(path.is_file() for path in (VITE, FRONT / "dist/index.html", JAR)):
        parser.error("Build the frontend and backend first. See README.md.")
    for name in ("java", "node", "pg_ctl", "psql", "initdb"):
        if not shutil.which(name):
            parser.error(f"Missing {name} on PATH. PostgreSQL also needs the vector extension.")
    if any(FRONT.glob(".env*")):
        parser.error("Use a clean frontend without Vite environment files.")
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(143))
    parent = Path(tempfile.gettempdir()).resolve()
    folder = Path(tempfile.mkdtemp(prefix="lm-preview-", dir=parent))
    try:
        preview(folder, args.check)
    except KeyboardInterrupt:
        pass
    finally:
        # Never remove a cluster after a failed shutdown or follow a replaced directory.
        if folder.resolve() != folder or folder.parent != parent or (folder / "data/postmaster.pid").exists():
            sys.exit(f"Could not verify shutdown. Preserving the preview directory {folder}")
        shutil.rmtree(folder)
