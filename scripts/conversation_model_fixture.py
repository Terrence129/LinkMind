#!/usr/bin/env python3
"""Loopback-only, explicitly launched fixture. Requests must contain synthetic data."""
import argparse
import base64
import hashlib
import struct
from collections import defaultdict, deque
import hmac
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
import secrets
import time
from threading import Condition


class Replay:
    def __init__(self, key, script=None):
        self.key = key
        self.script = script
        self.condition = Condition()
        self.plans = defaultdict(deque)
        self.rules = defaultdict(list)
        self.tools = deque()
        self.reservations = deque()
        self.gates = set()
        self.records = []
        self.rooms = {hour: "回放会议室-" + secrets.token_hex(4) for hour in (15, 16)}

    def record(self, kind, body):
        item = {"id": len(self.records) + 1, "kind": kind, "request": body, "events": []}
        self.records.append(item)
        return item

    def wait(self, gate):
        with self.condition:
            return self.condition.wait_for(lambda: gate in self.gates, 90)

    def mark(self, item, action):
        with self.condition:
            item["events"].append(action)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *_):
        pass

    @property
    def replay(self):
        return self.server.replay

    def send_json(self, value, status=200):
        body = json.dumps(value, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def control_allowed(self):
        expected = "Bearer " + self.replay.key
        actual = self.headers.get("Authorization", "")
        if hmac.compare_digest(expected.encode(), actual.encode()):
            return True
        self.send_json({"error": "control credential required"}, 403)
        return False

    def do_GET(self):
        if self.path == "/v1/responses" and self.headers.get("Upgrade", "").lower() == "websocket":
            if self.control_allowed():
                self.native_steer()
        elif self.path != "/control/records":
            self.send_json({"error": "not found"}, 404)
        elif self.control_allowed():
            with self.replay.condition:
                self.send_json(self.replay.records)

    def ws_message(self):
        payload = bytearray()
        expected_opcode = 1  # Text starts the message; subsequent frames are continuations.
        while True:
            header = self.rfile.read(2)
            if len(header) != 2 or header[0] & 0x7f != expected_opcode or not header[1] & 0x80:
                raise ValueError("unexpected WebSocket fixture frame")
            size = header[1] & 127
            if size == 126:
                size = struct.unpack("!H", self.rfile.read(2))[0]
            elif size == 127:
                size = struct.unpack("!Q", self.rfile.read(8))[0]
            if len(payload) + size > 1_000_000:
                raise ValueError("WebSocket fixture message too large")
            mask = self.rfile.read(4)
            frame = self.rfile.read(size)
            if len(mask) != 4 or len(frame) != size:
                raise ValueError("incomplete WebSocket fixture frame")
            payload.extend(byte ^ mask[index % 4] for index, byte in enumerate(frame))
            if header[0] & 0x80:
                return json.loads(payload)
            expected_opcode = 0

    def ws_event(self, kind, **payload):
        data = json.dumps({"type": kind, **payload}).encode()
        size = len(data)
        length = bytes([size]) if size < 126 else bytes([126]) + struct.pack("!H", size)
        self.wfile.write(bytes([0x81]) + length + data)
        self.wfile.flush()

    def native_steer(self):
        key = self.headers.get("Sec-WebSocket-Key", "")
        digest = hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()
        self.send_response(101)
        self.send_header("Upgrade", "websocket")
        self.send_header("Connection", "Upgrade")
        self.send_header("Sec-WebSocket-Accept", base64.b64encode(digest).decode())
        self.end_headers()
        self.connection.settimeout(12)
        self.close_connection = True
        try:
            original = self.ws_message()
            with self.replay.condition:
                self.replay.record("socket_create", original)
            mode = original["input"][-1]["content"]
            self.ws_event("response.created", response={"id": "resp_initial"})
            if mode.startswith("clean-retry-"):
                self.ws_event("response.output_text.delta", delta="已根据当前资料继续。")
                self.ws_event("response.completed", response={"id": "resp_initial", "status": "completed", "output": []})
                return
            self.ws_event("response.reasoning_summary_text.delta", item_id="rs_initial", summary_index=0,
                          delta="受控思考片段")
            steer = self.ws_message()
            with self.replay.condition:
                self.replay.record("socket_steer", steer)
            if steer["type"] != "response.steer" or steer["previous_response_id"] != "resp_initial":
                raise ValueError("wrong steering target")
            receipt = {"id": "steer_test", "previous_response_id": "resp_initial"}
            self.ws_event("response.steer.accepted", steer=receipt)
            if "native-drop" in mode:
                return
            if "native-tool" in mode:
                if "memory-pending" in mode and not self.replay.wait(mode):
                    return
                call = {"id": "fc_stale", "type": "function_call", "name": "lookup_rooms",
                        "call_id": "call_stale", "arguments": '{"hour":15,"seats":4}'}
                self.ws_event("response.completed", response={"id": "resp_initial", "status": "completed", "output": [call]})
                expected = [{"type": "function_call_output", "call_id": "call_stale"}]
                self.ws_event("response.steer.pending", steer=receipt, required_input=expected)
                follow = self.ws_message()
                with self.replay.condition:
                    self.replay.record("socket_required_input", follow)
                if follow["previous_response_id"] != "resp_initial" or len(follow["input"]) != 1:
                    raise ValueError("must send only the pending result")
            else:
                self.ws_event("response.incomplete", response={"id": "resp_initial", "status": "incomplete",
                                                             "incomplete_details": {"reason": "steered"}})
            self.ws_event("response.created", response={"id": "resp_successor"})
            self.ws_event("response.output_text.delta", delta=steer["input"][-1]["content"])
            self.ws_event("response.completed", response={"id": "resp_successor", "status": "completed", "output": []})
        except (OSError, ValueError, KeyError, struct.error):
            return

    def do_POST(self):
        if not self.control_allowed():
            return
        try:
            size = int(self.headers.get("Content-Length", "0"))
            if not 0 <= size <= 4_000_000:
                self.send_json({"error": "invalid request size"}, 400)
                return
            body = json.loads(self.rfile.read(size) or "{}")
            if self.path in ("/v1/chat/completions", "/v1/responses"):
                self.model(body)
            elif self.path == "/tools/rooms":
                self.rooms(body)
            elif self.path == "/tools/reserve":
                self.reserve(body)
            elif self.path == "/control":
                self.control(body)
            else:
                self.send_json({"error": "not found"}, 404)
        except (ValueError, KeyError, TypeError):
            self.send_json({"error": "invalid fixture input"}, 400)
        except OSError:
            self.close_connection = True

    def control(self, body):
        with self.replay.condition:
            match body["action"]:
                case "plan":
                    self.replay.plans[body["model"]].append(body["actions"])
                case "match":
                    self.replay.rules[body["model"]].append(body)
                case "tool":
                    self.replay.tools.append(body)
                case "reservation":
                    self.replay.reservations.append(body)
                case "release":
                    self.replay.gates.add(body["gate"])
                    self.replay.condition.notify_all()
                case _:
                    raise ValueError("unknown action")
        self.send_json({"ok": True})

    def model(self, body):
        with self.replay.condition:
            item = self.replay.record("model", body)
            item["path"] = self.path
            plans = self.replay.plans[body["model"]]
            rules = self.replay.rules[body["model"]]
            serialized = json.dumps(body, ensure_ascii=False)
            messages = body.get("messages", body.get("input", []))
            source_text = ""
            if any("sourceIncludes" in rule for rule in rules):
                try:
                    payload = json.loads(messages[-1].get("content", ""))
                    source_text = json.dumps(payload.get("sources", []), ensure_ascii=False)
                except (AttributeError, IndexError, TypeError, ValueError):
                    pass
            rule = next((rule for rule in rules
                         if all(term in serialized for term in rule["include"])
                         and not any(term in serialized for term in rule.get("exclude", []))
                         and all(term in source_text for term in rule.get("sourceIncludes", []))
                         and not any(term in source_text for term in rule.get("sourceExcludes", []))), None)
            if rule:
                rules.remove(rule)
                actions = rule["actions"]
                if "sourceIncludes" in rule:
                    # Resolve fixture labels from this exact page, including after a split or retry.
                    wire = json.dumps(actions, ensure_ascii=False)
                    for row in payload["sources"]:
                        wire = wire.replace("@source:" + row["quote"], row["ref"])
                    for row in payload["existingMemories"]:
                        wire = wire.replace("@note:" + row["statement"], row["ref"])
                    actions = json.loads(wire)
            elif messages and any(label in str(m.get("content", "")) for m in messages[:1] for label in
                                  ("Learn useful cross-conversation facts", "Organize these memory records")):
                # Background calls cannot consume a foreground fixture plan.
                system = str(messages[0].get("content", ""))
                value = '{"itemId":null,"topic":"Notes","cues":"","prominence":0}' if "Organize these memory records" in system else '{"proposals":[]}'
                if self.path == "/v1/responses":
                    actions = self.responses_default({"input": [{"role": "user", "content": value}]})
                else:
                    actions = [{"text": value}, {"finish": "stop"}, {"done": True}]
            elif self.replay.script is not None:
                actions = self.replay.script(body)
            else:
                actions = plans.popleft() if plans else (self.responses_default(body) if self.path == "/v1/responses" else [
                    {"text": "本机回放收到："}, {"delay": 0.9},
                    {"text": body["messages"][-1]["content"]},
                    {"finish": "stop"}, {"usage": {"prompt_tokens": 4, "completion_tokens": 3}}, {"done": True},
                ])
        if actions and "http_status" in actions[0]:
            self.send_json({"error": "fixture error"}, actions[0]["http_status"])
            return
        try:
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.flush()
            self.close_connection = True
            for action in actions:
                if "gate" in action and not self.replay.wait(action["gate"]):
                    return
                if "delay" in action:
                    time.sleep(action["delay"])
                if "eof" in action:
                    self.replay.mark(item, {"eof": True})
                    return
                if "event" in action:
                    data = json.dumps(action["event"], ensure_ascii=False)
                elif "done" in action:
                    data = "[DONE]"
                elif "usage" in action:
                    data = json.dumps({"choices": [], "usage": action["usage"]})
                elif "text" in action or "finish" in action:
                    delta = {"content": action["text"]} if "text" in action else {}
                    data = json.dumps({"choices": [{"index": 0, "delta": delta,
                                                    "finish_reason": action.get("finish")}]}, ensure_ascii=False)
                else:
                    continue
                self.wfile.write(("data: " + data + "\n\n").encode())
                self.wfile.flush()
                self.replay.mark(item, action)
        finally:
            self.replay.mark(item, {"closed": True})

    def responses_default(self, body):
        text = next((message["content"] for message in reversed(body["input"]) if message.get("role") == "user"), "")
        content = [{"type": "output_text", "text": text}]
        return [
            {"event": {"type": "response.output_text.delta", "delta": text}},
            {"event": {"type": "response.completed", "response": {
                "status": "completed", "output": [{"type": "message", "role": "assistant", "content": content}],
                "usage": {"input_tokens": 4, "output_tokens": 3}}}},
        ]

    def rooms(self, body):
        hour, capacity = body["hour"], body["capacity"]
        if type(hour) is not int or type(capacity) is not int or not 0 <= hour <= 23 or capacity < 1:
            raise ValueError("invalid search")
        with self.replay.condition:
            item = self.replay.record("room_lookup", body)
            plan = self.replay.tools.popleft() if self.replay.tools else {}
        gate = plan.get("gate")
        if gate and not self.replay.wait(gate):
            self.send_json({"error": "fixture gate timed out"}, 504)
            return
        seats = plan.get("seats", 8)
        matches = [{"name": self.replay.rooms[hour], "hour": hour, "seats": seats}] if hour in self.replay.rooms and capacity <= 8 else []
        self.replay.mark(item, {"receipt": matches})
        self.send_json({"rooms": matches})

    def reserve(self, body):
        operation_id = body["operationId"]
        with self.replay.condition:
            item = self.replay.record("room_reservation", body)
            plan = self.replay.reservations.popleft() if self.replay.reservations else {}
        gate = plan.get("gate")
        if gate and not self.replay.wait(gate):
            self.close_connection = True
            return
        receipt = {"reserved": True, "operationId": operation_id}
        self.replay.mark(item, {"receipt": receipt})
        if plan.get("drop"):
            self.close_connection = True
            return
        self.send_json(receipt)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=9091)
    args = parser.parse_args()
    key = os.environ.get("LINKMIND_REPLAY_CONTROL_KEY")
    if not key:
        parser.error("set LINKMIND_REPLAY_CONTROL_KEY")
    with ThreadingHTTPServer(("127.0.0.1", args.port), Handler) as server:
        server.replay = Replay(key)
        print(f"LinkMind conversation model fixture ready on 127.0.0.1:{args.port}", flush=True)
        server.serve_forever()
