#!/usr/bin/env python3
"""Replay WeChat with synthetic people and messages against a packaged LinkMind backend."""
import http.cookiejar
from datetime import datetime, timezone
from http.server import ThreadingHTTPServer
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
from tempfile import TemporaryDirectory
from secrets import token_hex
from threading import Thread
import time
from urllib.parse import urlsplit, parse_qs
from urllib.request import build_opener, HTTPCookieProcessor, ProxyHandler, Request
from urllib.error import HTTPError
from uuid import uuid4

sys.dont_write_bytecode = True
ROOT = Path(__file__).resolve().parent.parent
from conversation_model_fixture import Handler, Replay

account = "synthetic-" + str(uuid4())
account_status = dict(id=account, ownUsername="assistant", authenticated=True, connection="online")
path_prefix = "/v1/accounts/" + account
inbox = []
messages = {}
receipts = {}
sends = []
friends = {"friend"}
group_catalogue = {"group-a": "group-a", "group-b": "group-b", "departed": "departed"}
direct_catalogue = {"friend": "friend", "stranger": "stranger", "blocked": "blocked"}

def page(items, cursor=None):
    return {"items": items, "nextCursor": cursor, "coverage": {"partial": False}}

def event(thread, ident, text, *, sender=None, mention=False, every=False, origin="live", direction="incoming"):
    cursor = str(len(inbox) + 1)
    messages[ident] = dict(id=ident, threadId=thread, body=text, direction=direction, type=1,
                           senderId=sender or thread, createdAt=datetime.now(timezone.utc).isoformat(),
                           mentions=dict(state="known", self=mention, all=every))
    inbox.append(dict(cursor=cursor, kind="message.committed",
                      data=dict(threadId=thread, messageId=ident, origin=origin, direction=direction)))
    return cursor

class Sidecar(Handler):
    def do_GET(self):
        if self.path == "/control/records":
            return super().do_GET()
        if not self.control_allowed():
            return
        url = urlsplit(self.path)
        path = url.path
        query = parse_qs(url.query)
        if path == "/v1/accounts":
            return self.send_json({"items": [account_status]})
        if path == path_prefix:
            return self.send_json(account_status)
        if not path.startswith(path_prefix + "/"):
            return self.send_json({}, 404)
        route, _, ident = path[len(path_prefix) + 1:].partition("/")
        if route == "events" and not ident:
            return self.send_json({"nextCursor": str(len(inbox))})
        if route == "events" and ident == "stream":
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Connection", "close")
            self.end_headers()
            self.close_connection = True
            after = int(query["after"][0])
            try:
                for _ in range(10):
                    self.wfile.write(b": connected\n\n")
                    for record in inbox[after:]:
                        self.wfile.write(("data: " + json.dumps(record) + "\n\n").encode())
                        after = int(record["cursor"])
                    self.wfile.flush()
                    time.sleep(.2)
            except (BrokenPipeError, ConnectionResetError):
                pass
            return
        if route == "contacts" and not ident:
            return self.send_json(page([dict(id=person, relation="friend", blocked=False) for person in friends]
                                       + [dict(id="blocked", relation="friend", blocked=True)]))
        if route == "contacts":
            return self.send_json(dict(id=ident, relation="friend" if ident in friends else "unknown", blocked=ident == "blocked"))
        if route == "threads" and not ident:
            return self.send_json(page([dict(id=peer, kind="direct", displayName=name)
                                        for peer, name in direct_catalogue.items()]))
        if route == "threads":
            return self.send_json(dict(id=ident, kind="group" if ident.startswith("group") else "direct", displayName=ident))
        if route == "groups" and not ident:
            groups = [dict(id=peer, displayName=name, isInGroup=None) for peer, name in group_catalogue.items()]
            return self.send_json(page(groups[1:]) if query.get("cursor") == ["second+page"]
                                  else page(groups[:1], "second+page" if len(groups) > 1 else None))
        if route == "groups" and ident in group_catalogue:
            return self.send_json(dict(id=ident, isInGroup=ident != "departed"))
        if route == "messages" and ident in messages:
            return self.send_json(messages[ident])
        if route == "sends" and ident == "by-idempotency-key":
            key = query["key"][0]
            return self.send_json(receipts.get(key, {}), 200 if key in receipts else 404)
        return self.send_json({}, 404)

    def do_POST(self):
        if self.path != path_prefix + "/sends":
            return super().do_POST()
        if not self.control_allowed():
            return
        item = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        key = self.headers["Idempotency-Key"]
        sends.append(item)
        if item["text"] == "uncertain":
            self.close_connection = True
            return
        data = dict(id="send-" + key, state="accepted", destination=item["threadId"], serverId="receipt-" + key)
        receipts[key] = data
        if item["text"] == "recover after lost HTTP receipt":
            self.close_connection = True
        else:
            self.send_json(data, 202)

def wait(action, explanation, seconds=22):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        try:
            output = action()
            if output:
                return output
        except (HTTPError, OSError):
            pass
        time.sleep(.2)
    raise AssertionError(explanation)

def run(backend, fixture, web):
    username = f"replay-{test_namespace}-a"
    web_origin = f"http://127.0.0.1:{web}"
    origin = f"http://127.0.0.1:{backend}"
    opener = build_opener(ProxyHandler({}), HTTPCookieProcessor(http.cookiejar.CookieJar()))
    def req(path, data=None, side=False):
        root = f"http://127.0.0.1:{fixture}" if side else origin
        headers = {"Origin": web_origin, "Authorization": "Bearer " + key, "Content-Type": "application/json"}
        payload = None if data is None else json.dumps(data).encode()
        with opener.open(Request(root + path, payload, headers), timeout=5) as res:
            return None if res.status == 204 else json.load(res)

    wait(lambda: req("/api/health"), "Backend failed startup")
    req("/api/session", {"username": username, "password": password_a})
    try:
        req("/api/wechat/enable", {"provider": "fixture", "model": "wechat-check"})
        raise AssertionError("Unauthorized owner could enable")
    except HTTPError as e:
        assert e.code == 503
    req("/api/session", {"username": f"replay-{test_namespace}-b", "password": password_b})

    def directory():
        view = req("/api/wechat")
        return {thread["title"]: thread for thread in view["threads"]} if view["directoryStatus"] == "READY" else None

    available = wait(directory, "saved direct chats and groups were not discovered before enable")
    assert set(available) == {"friend", "group-a", "group-b"}, available
    assert req("/api/wechat")["enabled"] is False
    assert req(f"/api/wechat/threads/{available['group-b']['id']}") == []
    assert not req("/control/records", side=True) and not sends
    group_catalogue["group-new"] = "new group"
    group_catalogue["group-b"] = "renamed group"
    added = wait(lambda: view if (view := directory()) and "new group" in view else None,
                 "a newly available group did not appear on refresh")
    assert added["renamed group"]["id"] == available["group-b"]["id"]
    del group_catalogue["group-new"]
    group_catalogue["group-b"] = "group-b"
    wait(lambda: (view := directory()) and "new group" not in view and "group-b" in view,
         "a removed group remained available")
    assert not req("/control/records", side=True) and not sends
    print("Passed read-only directory discovery, pagination, rename, removal and pre-enable display", flush=True)
    req("/api/wechat/enable", {"provider": "fixture", "model": "wechat-check"})

    def plan(match, actions, gate=None):
        if gate: actions[0]["gate"] = gate
        req("/control", dict(action="match", model="wechat-check", include=match, actions=[*actions, {"done": True}]), side=True)

    def reply(match, text, gate=None, *, include=()):
        plan([match, *include], [{"text": text}, {"finish": "stop"}], gate)

    def tool(match, name, arguments, *, include=()):
        plan([match, *include], [{"event": {"choices": [{"index": 0, "delta": {"tool_calls": [{
            "index": 0, "id": name, "type": "function", "function": {
                "name": name, "arguments": json.dumps(arguments)}}]}, "finish_reason": "tool_calls"}]}}])

    def wechat_thread(title):
        return next((t for t in req("/api/wechat")["threads"] if t["title"] == title), None)

    known_threads = {title: thread["id"] for title, thread in available.items()}

    def activities(title):
        selected = wechat_thread(title)
        if selected:
            known_threads[title] = selected["id"]
        return req("/api/wechat/threads/" + known_threads[title]) if title in known_threads else []

    def prior_receipt(question, tool_name):
        records = req("/control/records", side=True)
        for record in reversed(records):
            payload = record["request"]
            if question not in json.dumps(payload, ensure_ascii=False):
                continue
            for message in reversed(payload["messages"]):
                if message["role"] == "tool" and message.get("tool_call_id") == tool_name:
                    return json.loads(message["content"])["receipt"]
        return None

    def item(title, text, **status):
        return next((x for x in activities(title) if x["text"] == text
                     and all(x[k] == v for k, v in status.items())), None)

    introduction = "能介绍一下你自己吗？"
    direct_reply = "我是 Yaqi 开发的个人助手。"
    tool(introduction, "get_agent_profile", {})
    reply(introduction, direct_reply, include=("supportedModelApis",))
    event("friend", "dm-1", introduction)
    wait(lambda: item("friend", introduction, sendState="ACCEPTED"), "profile continuation or direct reply failed")
    event("friend", "dm-1", introduction)  # Duplicate commit on a fresh cursor
    event("friend", "dm-catchup", "dm-history", origin="catchup")
    event("friend", "dm-self", "own sent message", direction="outgoing")
    event("stranger", "dm-no-friend", "stranger message")
    event("group-a", "g-plain", "a plain @assistant is text", sender="member")
    event("group-a", "g-all", "attention to everyone", sender="member", every=True)
    reply("only-a", "group A answer")
    reply("only-b", "group B answer")
    event("group-a", "g-a", "only-a", sender="member", mention=True)
    event("group-b", "g-b", "only-b", sender="different member", mention=True)
    wait(lambda: item("group-a", "only-a", sendState="ACCEPTED"), "group A failed")
    wait(lambda: item("group-b", "only-b", sendState="ACCEPTED"), "group B failed")

    records = req("/control/records", side=True)
    payloads = [json.dumps(r["request"], ensure_ascii=False) for r in records]
    assert len(payloads) == 4, len(payloads)
    assert "supportedModelApis" not in payloads[0]
    assert {t["function"]["name"] for t in records[0]["request"]["tools"]} == {
        "get_agent_profile", "decide_wechat_message"}
    profile = next(json.loads(message["content"])["receipt"]
                   for message in records[1]["request"]["messages"] if message["role"] == "tool")
    assert profile["identity"]["developer"] == "Yaqi"
    assert profile["currentModel"]["id"] == "wechat-check"
    assert all("supportedModelApis" not in p for p in payloads[2:])
    assert all(not ("only-a" in p and "only-b" in p)
               and not (introduction in p and ("only-a" in p or "only-b" in p)) for p in payloads)
    assert {s["threadId"]: s["text"] for s in sends} == {
        "friend": direct_reply, "group-a": "group A answer", "group-b": "group B answer"}
    assert len(sends) == 3
    print("Passed on-demand Profile, ordinary reply, group-mention filtering, isolation and deduplication", flush=True)

    tool("request decision", "decide_wechat_message", dict(decision="ASK", text="Ask owner privately"))
    event("group-a", "g-question", "request decision", sender="another", mention=True)
    question = wait(lambda: item("group-a", "request decision", canAnswer=True), "Question not shown")
    assert len(sends) == 3
    reply("authorized owner answer", "owner-approved response")
    answer = {"turn": question["turn"], "text": "authorized owner answer"}
    req("/api/wechat/questions/" + question["id"], answer)
    wait(lambda: item("group-a", "request decision", sendState="ACCEPTED"), "Question did not continue")
    assert sends[-1] == {"threadId": "group-a", "text": "owner-approved response"}
    try:
        req("/api/wechat/questions/" + question["id"], answer)
        raise AssertionError("Owner answer was applied twice")
    except HTTPError as e:
        assert e.code == 409

    reply("withdraw friendship", "never send to non-friend", gate="friend")
    event("friend", "dm-friend-revoke", "withdraw friendship")
    wait(lambda: any("withdraw friendship" in json.dumps(r["request"]) for r in req("/control/records", side=True)),
         "friendship case not started")
    friends.remove("friend")
    req("/control", dict(action="release", gate="friend"), side=True)
    wait(lambda: item("friend", "withdraw friendship", sendState="CANCELLED"), "removed friend received a send")
    assert len(sends) == 4
    friends.add("friend")

    reply("drop receipt", "recover after lost HTTP receipt")
    event("friend", "dm-drop", "drop receipt")
    wait(lambda: item("friend", "drop receipt", sendState="ACCEPTED"), "lost receipt not reconciled")
    reply("unknown outcome", "uncertain")
    event("group-b", "g-unknown", "unknown outcome", sender="another", mention=True)
    wait(lambda: item("group-b", "unknown outcome", sendState="UNKNOWN"), "unknown status absent")

    reply("switch off", "must not send after disable", gate="power-off")
    event("friend", "dm-off", "switch off")
    wait(lambda: any("switch off" in json.dumps(r["request"]) for r in req("/control/records", side=True)),
         "disable case not started")
    req("/api/wechat/disable", {})
    req("/control", dict(action="release", gate="power-off"), side=True)
    wait(lambda: item("friend", "switch off", sendState="CANCELLED"), "disable failed to cancel queued reply")
    assert len(sends) == 6 and sum(s["text"] == "uncertain" for s in sends) == 1
    assert {x["entry"] for x in req("/api/conversations")} <= {"MAIN", "CHAT"}
    print("Passed private owner clarification, revoke, unknown/no retry, receipt reconciliation and hidden external threads", flush=True)

    req("/api/wechat/enable", {"provider": "fixture", "model": "wechat-check"})
    friend_path = "/api/wechat/threads/" + wechat_thread("friend")["id"]
    token = req(friend_path + "/owner-link", {})["code"]
    event("group-a", "bad-link", token, sender="member", mention=True)
    event("friend", "good-link", token)
    wait(lambda: wechat_thread("friend")["ownerLinked"], "owner WeChat was not linked")
    assert len(sends) == 6

    statement = "Remember: the SunRoom meeting is at 3 PM. Private reason: mountain-otter."
    tool(statement, "memory_save", {"statement": statement, "quote": statement, "fields": [
        {"name": "time", "text": "SunRoom meeting is at 3 PM"}]})
    reply(statement, "Saved the SunRoom meeting time.", include=("itemId",))
    event("friend", "owner-memory-save", statement)
    wait(lambda: item("friend", statement, sendState="ACCEPTED"), "owner memory save did not complete")
    saved = prior_receipt(statement, "memory_save")
    assert saved["status"] == "SUCCEEDED", saved

    web_chat = req("/api/conversations", {})["id"]
    def web_turn(question, conversation=web_chat):
        submission = {"clientMessageId": str(uuid4()), "text": question, "provider": "fixture", "model": "wechat-check"}
        turn = req(f"/api/conversations/{conversation}/turns", submission)["turnId"]
        def completed():
            result = req("/api/turns/" + turn)
            return result if result["turn"]["state"] == "COMPLETED" else None
        return wait(completed, "ordinary Web turn failed")

    def read_args(query):
        return {"query": query, "kind": "revisions"}
    lookup = "Look up SunRoom in my private memory."
    tool(lookup, "memory_search", read_args("SunRoom"))
    reply(lookup, "Found the SunRoom meeting.", include=("revisions",))
    web_turn(lookup)
    found = prior_receipt(lookup, "memory_search")
    assert any(r["itemId"] == saved["itemId"] for r in found["revisions"]), found

    group_prompt = "Look up SunRoom for this group."
    tool(group_prompt, "memory_search", read_args("SunRoom"))
    reply(group_prompt, "There is no shared answer.", include=("revisions",))
    event("group-a", "group-no-grant", group_prompt, sender="member", mention=True)
    wait(lambda: item("group-a", group_prompt, sendState="ACCEPTED"), "group lookup did not complete")
    assert prior_receipt(group_prompt, "memory_search")["revisions"] == []

    resolve = "Find the group-a WeChat audience."
    tool(resolve, "resolve_audience", {"query": "group-a"})
    reply(resolve, "Found the audience.", include=("audiences",))
    directory = web_turn(resolve)
    resolved = next(t["receipt"] for t in directory["tools"] if t["tool"] == "resolve_audience")
    audience = resolved["audiences"][0]["id"]
    grant = "Allow group-a to know the SunRoom meeting time."
    tool(grant, "memory_grant", {"itemId": saved["itemId"], "expectedRevision": 1,
                                  "audienceId": audience, "field": "time", "continuous": False})
    reply(grant, "Time shared only with group-a.", include=("grantId",))
    result = web_turn(grant)
    assert any(t["tool"] == "memory_grant" and t["state"] == "SUCCEEDED" for t in result["tools"]), result

    shared = "What is the SunRoom meeting time shared here?"
    tool(shared, "memory_search", read_args("SunRoom"))
    reply(shared, "The meeting is at 3 PM.", include=("SunRoom meeting is at 3 PM",))
    event("group-a", "group-allowed", shared, sender="member", mention=True)
    wait(lambda: item("group-a", shared, sendState="ACCEPTED"), "shared group reply did not complete")
    group_receipt = prior_receipt(shared, "memory_search")
    assert [r["statement"] for r in group_receipt["revisions"]] == ["SunRoom meeting is at 3 PM"]
    assert "mountain-otter" not in json.dumps(group_receipt)

    grant_receipt = next(t["receipt"] for t in result["tools"] if t["tool"] == "memory_grant")
    revoke = "Withdraw group-a permission to see the SunRoom time."
    tool(revoke, "memory_revoke", {"grantId": grant_receipt["grantId"], "quote": revoke})
    reply(revoke, "The group grant was withdrawn.", include=("grantId",))
    revoked = web_turn(revoke)
    assert any(t["tool"] == "memory_revoke" and t["state"] == "SUCCEEDED" for t in revoked["tools"]), revoked
    after_revoke = "Does this group still have permission to see the SunRoom time?"
    tool(after_revoke, "memory_search", read_args("SunRoom"))
    reply(after_revoke, "The group has no shared time.", include=("revisions",))
    event("group-a", "group-revoked", after_revoke, sender="member", mention=True)
    wait(lambda: item("group-a", after_revoke, sendState="ACCEPTED"), "group grant revocation was not applied")
    assert prior_receipt(after_revoke, "memory_search")["revisions"] == []
    after_payloads = [r["request"] for r in req("/control/records", side=True)
                      if after_revoke in json.dumps(r["request"])]
    assert all("The meeting is at 3 PM." not in json.dumps(payload) for payload in after_payloads)

    main = req("/api/conversations/main", {})["id"]
    history = req(f"/api/conversations/{main}/messages")
    assert any(message["role"] == "user" and message["text"] == statement for message in history["messages"])

    assignment = "Track the delivery until I choose a destination."
    title = "Delivery destination"
    worker_instruction = "Wait for the owner to choose the delivery destination."
    question = "Which destination should I use?"
    tool(assignment, "accept_work", {"title": title, "goal": worker_instruction})
    reply(assignment, "I am tracking the delivery.", include=("workId",))
    tool(worker_instruction, "wait_for_work_input", {"question": question, "eventKey": None})
    event("friend", "owner-assign-work", assignment)
    wait(lambda: item("friend", assignment, sendState="ACCEPTED"), "WeChat assignment acknowledgement failed")

    def waiting_work():
        return next((work for work in req(f"/api/conversations/{main}/work")
                     if work["title"] == title and work["state"] == "WAITING"), None)

    work = wait(waiting_work, "WeChat work or question did not reach the Web assistant")
    wait(lambda: any(s["threadId"] == "friend" and s["text"] == title + "\n" + question for s in sends),
         "Worker question did not reach WeChat")
    answer = "Use the east entrance."
    report = "Delivery is set for the east entrance."
    tool(answer, "report_work", {"text": report})
    req(f"/api/work/{work['id']}/reply", {"operationId": str(uuid4()), "version": work["version"], "text": answer})
    wait(lambda: any(s["threadId"] == "friend" and s["text"] == title + "\n" + report for s in sends),
         "Worker result did not reach WeChat")
    assert req(f"/api/work/{work['id']}")["state"] == "COMPLETED"

    progress = "What was the outcome of my delivery assignment?"
    tool(progress, "read_work", {"workId": work["id"]})
    reply(progress, report, include=("deliveries",))
    event("friend", "owner-read-web-work", progress)
    wait(lambda: item("friend", progress, sendState="ACCEPTED"), "WeChat could not read the shared work")

    web_assignment = "On the Web, start tracking the sign-off."
    web_title = "Sign-off choice"
    web_goal = "Ask the owner which sign-off to use."
    web_question = "Which sign-off do you want?"
    tool(web_assignment, "accept_work", {"title": web_title, "goal": web_goal})
    reply(web_assignment, "Started tracking the sign-off.", include=("workId",))
    tool(web_goal, "wait_for_work_input", {"question": web_question, "eventKey": None})
    web_turn(web_assignment, main)
    wait(lambda: any(s["text"] == web_title + "\n" + web_question for s in sends),
         "Web work question did not reach WeChat")
    active = next(w for w in req(f"/api/conversations/{main}/work") if w["title"] == web_title)
    choose = "Use the short sign-off."
    outcome = "The short sign-off is ready."
    tool(choose, "manage_work", {"workId": active["id"], "version": active["version"], "action": "reply", "text": choose})
    tool(choose, "report_work", {"text": outcome}, include=("You are the worker for one accepted delegation.",))
    reply(choose, "I passed that to the worker.", include=("deliveries",))
    event("friend", "owner-answer-web-work", choose)
    wait(lambda: any(s["text"] == web_title + "\n" + outcome for s in sends),
         "The Web-originated work did not process the answer from WeChat")
    assert req(f"/api/work/{active['id']}")["state"] == "COMPLETED"
    assert not any(s["text"] == "Started tracking the sign-off." for s in sends)

    req(friend_path + "/owner-unlink", {})
    assert not wechat_thread("friend")["ownerLinked"]
    after = "Can the now unlinked friend see private facts?"
    reply(after, "I can use the information in this WeChat conversation.")
    event("friend", "owner-unlinked", after)
    wait(lambda: item("friend", after, sendState="ACCEPTED"), "unlinked friend reply failed")
    payload = next(r["request"] for r in req("/control/records", side=True)
                   if after in json.dumps(r["request"]))
    assert not {"memory_search", "accept_work", "manage_work"} & {t["function"]["name"] for t in payload["tools"]}
    assert "mountain-otter" not in json.dumps(payload) and token not in json.dumps(req("/control/records", side=True))
    req("/api/wechat/disable", {})
    print("Passed owner pairing, shared main conversation, cross-entry work and memory, group grants and unlink", flush=True)

def free_port():
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        return probe.getsockname()[1]

test_namespace = str(uuid4())
key, password_a, password_b = (token_hex(20) for _ in range(3))
backend = free_port()
web = free_port()
java_home = os.environ.get("JAVA_HOME") or subprocess.check_output(["/usr/libexec/java_home", "-v", "21"], text=True).strip()
java = str(Path(java_home) / "bin/java")
event("friend", "initial-history", "before switch")
with ThreadingHTTPServer(("127.0.0.1", 0), Sidecar) as stub, TemporaryDirectory(prefix="linkmind-wechat-") as temp:
    stub.replay = Replay(key)
    Thread(target=stub.serve_forever, daemon=True).start()
    port = stub.server_port
    env = os.environ | {
        "SPRING_PROFILES_ACTIVE": "replay", "LINKMIND_HTTP_PORT": str(backend),
        "LINKMIND_WEB_ORIGIN": f"http://127.0.0.1:{web}",
        "LINKMIND_REPLAY_NAMESPACE": test_namespace, "LINKMIND_REPLAY_PASSWORD_A": password_a,
        "LINKMIND_REPLAY_PASSWORD_B": password_b,
        "LINKMIND_WECHAT_OWNER": f"replay-{test_namespace}-b",
        "LINKMIND_WECHAT_PORT": str(port), "AGENTWECHAT_CLI_KEY": key,
        "LINKMIND_MODEL_URL": f"http://127.0.0.1:{port}/v1/chat/completions",
        "LINKMIND_MODEL_PROVIDER": "fixture", "LINKMIND_MODEL_ID": "wechat-check",
        "LINKMIND_MODEL_PROTOCOL": "deepseek-chat", "LINKMIND_MODEL_KEY": key,
        "LINKMIND_CUSTOM_CONTEXT_WINDOW": "131072", "LINKMIND_CUSTOM_MAX_OUTPUT": "16384",
        "LINKMIND_MODEL_THINKING": "false", "LINKMIND_DREAMING_ENABLED": "false", "LINKMIND_DB_NAME": "linkmind_demo",
        "LINKMIND_WECHAT_ACCOUNT": account,
        "LINKMIND_ALT_MODEL_URL": "", "LINKMIND_ALT_MODEL_PROVIDER": "", "LINKMIND_ALT_MODEL_ID": "",
    }
    with open(Path(temp) / "backend.log", "w+") as log:
        process = subprocess.Popen([java, "-jar", "backend/target/linkmind-backend-0.0.1-SNAPSHOT.jar"],
                                   env=env, cwd=ROOT, stdout=log, stderr=log)
        try:
            # Replay password A checks isolation. B is the one configured hardware owner.
            run(backend, port, web)
        except BaseException:
            log.seek(0)
            print(log.read()[-11000:], file=sys.stderr)
            raise
        finally:
            process.terminate()
            process.wait(timeout=15)
