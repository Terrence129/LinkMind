"""Real account, chat, turn and memory APIs. Only the ordered tool proposals are simulated."""
from contextlib import contextmanager
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
from threading import Thread
import time
from uuid import uuid4

from offline import HOST, ROOT, child, clean, port, require

DUMMY = "no-authority-local-fixture"


class Fixture(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_POST(self):
        server = self.server
        if (self.path != "/chat/completions" or self.headers.get("Authorization") != "Bearer " + DUMMY
                or not server.pending):
            server.invalid += 1
            self.send_error(403)
            return
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        server.requests.append(body)
        delta = server.pending.pop(0)
        finish = "tool_calls" if "tool_calls" in delta else "stop"
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()
        message = dict(choices=[dict(delta=delta, finish_reason=finish)])
        self.wfile.write(("data: " + json.dumps(message) + "\n\ndata: [DONE]\n\n").encode())


class Chat:
    def __init__(self, api_port, server):
        self.port, self.server, self.cookie = api_port, server, ""

    def http(self, path, body=None):
        connection = HTTPConnection(HOST, self.port, timeout=10)
        try:
            headers = {"Content-Type": "application/json", "Origin": f"http://{HOST}:{self.port}"}
            if self.cookie:
                headers["Cookie"] = self.cookie
            connection.request("GET" if body is None else "POST", "/api/" + path,
                               None if body is None else json.dumps(body), headers)
            response = connection.getresponse()
            content = response.read()
            require(200 <= response.status < 300, f"HTTP {response.status} on {path}")
            if response.getheader("Set-Cookie"):
                self.cookie = response.getheader("Set-Cookie").split(";")[0]
            return json.loads(content) if content else None
        finally:
            connection.close()

    def turn(self, text, tool, **args):
        chat = self.http("conversations", {})["id"]
        first = len(self.server.requests)
        call = dict(index=0, id=str(uuid4()), type="function",
                    function=dict(name="memory_" + tool, arguments=json.dumps(args)))
        self.server.pending = [dict(tool_calls=[call]), dict(content="好。")]
        turn = self.http("conversations/" + chat + "/turns", dict(text=text, provider="fixture",
                         model="lab", clientMessageId=str(uuid4())))["turnId"]
        deadline = time.monotonic() + 25
        while True:
            snapshot = self.http("turns/" + turn)["turn"]
            if snapshot["state"] not in ("RUNNING", "QUEUED"):
                break
            require(time.monotonic() < deadline, "HTTP turn timeout")
            time.sleep(.08)
        require(snapshot["state"] == "COMPLETED" and not self.server.pending,
                f"Unexpected terminal state for {tool} {snapshot}")
        requests = self.server.requests[first:]
        require(len(requests) == 2, "Unexpected request count")
        last = requests[1]["messages"][-1]
        require(last["role"] == "tool", "No tool result in follow-up")
        receipt = json.loads(last["content"])["receipt"]
        require(receipt.get("status") == "SUCCEEDED", f"Unsuccessful {tool} receipt {receipt}")
        return receipt, json.dumps(requests, ensure_ascii=False)


@contextmanager
def backend(home, db, fixture):
    api = port()
    endpoint = f"http://{HOST}:{fixture.server_port}/chat/completions"
    env = clean(home)
    env.update(SPRING_PROFILES_ACTIVE="replay", LINKMIND_HTTP_PORT=str(api),
               LINKMIND_MODEL_PROVIDER="fixture", LINKMIND_MODEL_ID="lab", LINKMIND_MODEL_KEY=DUMMY,
               LINKMIND_MODEL_PROTOCOL="deepseek-chat", LINKMIND_MODEL_URL=endpoint,
               LINKMIND_CUSTOM_CONTEXT_WINDOW="32768", LINKMIND_CUSTOM_MAX_OUTPUT="4096",
               LINKMIND_WEB_ORIGIN=f"http://{HOST}:{api}", LINKMIND_DREAMING_ENABLED="false",
               LINKMIND_MAX_STEPS="3", LINKMIND_MEMORY_TIME_ZONE="Asia/Singapore",
               LINKMIND_REPLAY_PASSWORD_A=str(uuid4()), LINKMIND_REPLAY_PASSWORD_B=str(uuid4()),
               LINKMIND_DB_PORT=db["PGPORT"], LINKMIND_DB_NAME="linkmind_lab",
               LINKMIND_DB_USER=db["PGUSER"], LINKMIND_DB_PASSWORD=db["PGPASSWORD"])
    require(fixture.server_address == (HOST, fixture.server_port) and db["PGHOST"] == HOST,
            "Nonlocal fixture")
    jar = ROOT / "backend/target/linkmind-backend-0.0.1-SNAPSHOT.jar"
    command = ["java", "-Djava.net.preferIPv4Stack=true", "-Duser.home=" + str(home), "-jar", str(jar)]
    with child(command, env, home, "spring") as process:
        a, b = Chat(api, fixture), Chat(api, fixture)
        deadline = time.monotonic() + 60
        while True:
            require(process.poll() is None and time.monotonic() < deadline, "Backend did not start")
            try:
                a.http("health")
                break
            except OSError:
                time.sleep(.15)
        for chat, key in ((a, "a"), (b, "b")):
            chat.http("session", dict(username="replay-" + key, password=env["LINKMIND_REPLAY_PASSWORD_" + key.upper()]))
        yield a, b


def smoke(home, db, sql):
    checks = {}
    with HTTPServer((HOST, 0), Fixture) as server:
        server.requests, server.pending, server.invalid = [], [], 0
        Thread(target=server.serve_forever, daemon=True).start()
        try:
            first = "航模社的工具柜在云雀楼。"
            second = "航模社的工具柜迁到了海棠楼。"
            with backend(home, db, server) as (a, b):
                saved, _ = a.turn(first, "save", quote=first, statement=first, validFrom="2025-01-01")
                item = saved["itemId"]
                a.turn(second, "revise", itemId=item, expectedRevision=1, quote=second,
                       statement=second, validFrom="2025-05-01")
                old, _ = a.turn("一月份柜子在哪里？", "get", itemId=item, asOf="2025-01-20")
                checks["http/past"] = [r["statement"] for r in old["revisions"]] == [first]
                current, _ = a.turn("帮我查一下工具柜。", "search", query="工具柜")
                checks["http/current"] = [r["statement"] for r in current["revisions"]] == [second]
                original = current["revisions"][0]["sourceId"]
                foreign, transcript = b.turn("查一下柜子。", "get", itemId=item)
                checks["owner/http"] = (foreign["revisions"] == [] and
                                        all(t not in transcript for t in (first, second, original)))
                mine = a.http("memory/overview?view=notes")
                other = b.http("memory/overview?view=notes")
                checks["http/settings"] = [r["statement"] for r in mine["revisions"]] == [second]
                checks["owner/settings"] = (other["revisions"] == [] and other["background"] == []
                                            and original not in json.dumps(other))
                copy, _ = a.turn(second, "support", itemId=item, expectedRevision=2, quote=second)
                checks["duplicate/another-source"] = copy["sourceId"] != original and copy["revision"] == 2
                a.turn("只撤回第二次重复的说明。", "revoke_source", sourceId=copy["sourceId"])
                kept, _ = a.turn("重查工具柜。", "get", itemId=item)
                checks["duplicate/keep-original"] = [r["sourceId"] for r in kept["revisions"]] == [original]
                removed, _ = a.turn("核对第二份资料还能不能读到。", "get", sourceId=copy["sourceId"], quote=second)
                checks["withdrawn/duplicate-source"] = (removed["history"] == [] and
                                                       copy["sourceId"] not in json.dumps(kept))
                a.turn("请撤回地点变更的原话。", "revoke_source", sourceId=original)
            # Same cluster, new JVM and login. Inspect tool receipts as well as actual model payloads.
            with backend(home, db, server) as (a, _):
                after, transcript = a.turn("再核对现在的柜子位置。", "get", itemId=item)
                checks["withdrawn/http-restart"] = (after["revisions"] == [] and
                                                    all(t not in transcript for t in (second, original, copy["sourceId"])))
                past, _ = a.turn("年初的原记录还在吗？", "get", itemId=item, asOf="2025-01-20")
                checks["http/independent-history"] = [r["statement"] for r in past["revisions"]] == [first]
            require(server.invalid == 0 and not server.pending, "Unexpected model requests")
            require(int(sql("select count(*) from conversation_model_call")) == len(server.requests),
                    "Model journal differs from the local fixture")
            endpoint = f"http://{HOST}:{server.server_port}/chat/completions"
            require(sql(f"""select count(*) from conversation_model_call m join conversation_turn t on t.id=m.turn_id
                        where t.provider <> 'fixture' or t.model <> 'lab'
                           or (t.configuration->>'url') is distinct from '{endpoint}'""") == "0",
                    "Unexpected model route")
            return checks, len(server.requests)
        finally:
            server.shutdown()
