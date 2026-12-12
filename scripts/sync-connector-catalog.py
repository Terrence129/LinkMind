#!/usr/bin/env python3
"""Build a local LinkMind catalog from public MCP Registry metadata. Never call listed servers."""

import argparse
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import stat
import sys
import tempfile
from urllib.parse import urlencode, urlsplit

REGISTRY = "registry.modelcontextprotocol.io"
OFFICIAL = "io.modelcontextprotocol.registry/official"
BUNDLED = Path(__file__).resolve().parents[1] / "backend/src/main/resources/connectors/applications.json"
MAX_PAGE = 8 * 1024 * 1024
MAX_FILE = 32 * 1024 * 1024
MARKER = "LinkMind/sync-connector-catalog/v1"
HOST = re.compile(r"(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?")


def fetch(cursor):
    # Direct TLS connection. No ambient proxy, credentials, cookies, redirects or free-form query.
    params = {"version": "latest", "limit": 50}
    if cursor:
        params["cursor"] = cursor
    connection = http.client.HTTPSConnection(REGISTRY, timeout=20)
    try:
        connection.request("GET", "/v0.1/servers?" + urlencode(params), headers={"Accept": "application/json"})
        with connection.getresponse() as response:
            if response.status != 200:
                raise ValueError(f"Registry 返回 HTTP {response.status}，已中止同步")
            declared = response.length
            data = response.read(MAX_PAGE + 1)
            if len(data) > MAX_PAGE or (declared is not None and len(data) != declared):
                raise ValueError("Registry 响应过大或不完整")
            return json.loads(data)
    finally:
        connection.close()


def endpoint(raw):
    """Conservative subset of ConnectorHttp.validate. DNS validation stays in ConnectorHttp at use time."""
    if not isinstance(raw, str) or len(raw) > 2048 or not raw.isascii() or not raw.isprintable():
        return None
    try:
        u = urlsplit(raw)
        host = u.hostname or ""
        port = u.port
    except ValueError:
        return None
    if (not raw.startswith("https://") or "?" in raw or "#" in raw or "@" in u.netloc
            or u.netloc.endswith(":") or port == 0 or len(host) > 253 or not HOST.fullmatch(host)
            or host.endswith((".local", ".internal", ".localhost", ".home.arpa"))
            or not re.fullmatch(r"(?:/[A-Za-z0-9._~-]+)*/?", u.path)
            or any(part in (".", "..") for part in u.path.split("/"))):
        return None
    address = host if port in (None, 443) else f"{host}:{port}"
    return f"https://{address}{u.path or '/'}"


def text(value, limit):
    if not isinstance(value, str):
        return ""
    # Keep Java UTF-16 length within the catalog loader's field limits.
    clean = "".join(c if c.isprintable() else " " for c in value)
    return " ".join(clean.split()).encode("utf-16-le")[:2*limit].decode("utf-16-le", errors="ignore")


def entries(item):
    meta = item["_meta"][OFFICIAL]
    server = item["server"]
    if not isinstance(server, dict) or not isinstance(meta.get("status"), str):
        raise ValueError("Registry 记录缺少必要字段")
    if meta["status"] != "active" or meta.get("isLatest", True) is not True:
        return
    publisher = text(server["name"], 200)
    if not publisher or publisher != server["name"]:
        return
    name = text(server.get("title"), 180) or publisher
    description = text(server.get("description"), 650)
    remotes = server.get("remotes") or []
    if not isinstance(remotes, list):
        raise ValueError("Registry 远程服务清单无效")
    for remote in remotes:
        if remote["type"] != "streamable-http":
            continue
        url = endpoint(remote["url"])
        if not url:
            continue
        digest = hashlib.sha256((publisher + "\n" + url).encode()).hexdigest()
        yield {"id": "mcp-" + digest, "name": name, "endpoint": url, "publisher": publisher,
               "description": f"MCP Registry · {publisher}  {description}".strip()}


def collect():
    seen = {endpoint(row["endpoint"]) for row in json.loads(BUNDLED.read_bytes())}
    rows = []
    cursors = set()
    cursor = None
    for _ in range(2000):
        page = fetch(cursor)
        items = page["servers"]
        metadata = page["metadata"]
        if (not isinstance(items, list) or type(metadata["count"]) is not int
                or metadata["count"] != len(items) or len(items) > 50):
            raise ValueError("Registry 分页数量不符")
        for item in items:
            for row in entries(item):
                if row["endpoint"] not in seen:
                    seen.add(row["endpoint"])
                    rows.append(row)
        cursor = metadata.get("nextCursor")
        if cursor is None or cursor == "":
            if not rows:
                raise ValueError("没有可用的远程 MCP 应用，保留原目录")
            return rows
        if not items or not isinstance(cursor, str) or not 0 < len(cursor) <= 4096 or cursor in cursors:
            raise ValueError("Registry 翻页游标无效或重复")
        cursors.add(cursor)
    raise ValueError("Registry 分页超出上限，保留原目录")


def serialize(rows):
    def dump(data):
        return (json.dumps(data, ensure_ascii=False, separators=(",", ":")) + "\n").encode()

    marker = {"generator": MARKER, "sha256": hashlib.sha256(dump(rows)).hexdigest()}
    data = dump([{**rows[0], "_linkmind": marker}, *rows[1:]])
    if len(data) > MAX_FILE:
        raise ValueError("生成文件超出目录上限 32 MiB")
    return data


def previous(path):
    try:
        info = path.lstat()
    except FileNotFoundError:
        return None
    if not stat.S_ISREG(info.st_mode) or info.st_size > MAX_FILE or info.st_nlink != 1:
        raise ValueError("拒绝覆盖非常规文件、链接或超大文件")
    data = path.read_bytes()
    records = json.loads(data)
    if not isinstance(records, list) or not records or not isinstance(records[0], dict):
        raise ValueError("拒绝覆盖其他文件")
    records[0].pop("_linkmind", None)
    if data != serialize(records):
        raise ValueError("拒绝覆盖其他文件或手工编辑的目录，请指定新路径")
    return data


def sync(path):
    old = previous(path)
    rows = collect()
    data = serialize(rows)
    # Publish a complete document in the destination directory. Never expose partial pages to the app.
    stream = tempfile.NamedTemporaryFile(dir=path.parent, delete=False)
    temp = Path(stream.name)
    try:
        with stream:
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
        if old is None:
            os.link(temp, path)  # atomic create, fails if a concurrent creator already owns the target
        elif old != previous(path):
            raise ValueError("同步期间目标目录已更改，保留现有文件")
        elif old != data:
            os.replace(temp, path)
    finally:
        temp.unlink(missing_ok=True)
    return len(rows)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True, help="新 JSON 文件或本工具上次生成的未编辑文件")
    args = parser.parse_args()
    try:
        print(f"已收录 {sync(args.output)} 个公开 MCP 服务地址，尚未验证连接。")
    except (OSError, http.client.HTTPException, ValueError, TypeError, KeyError, AttributeError, RecursionError):
        sys.exit("同步未完成，未替换已有目录。请检查网络、Registry 分页格式及输出文件是否由本工具生成且未经编辑。")
