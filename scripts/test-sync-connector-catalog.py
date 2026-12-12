"""Offline tests for scripts/sync-connector-catalog.py. Neither registry nor listed endpoints are contacted."""

import importlib.util
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from urllib.parse import parse_qs, urlsplit

spec = importlib.util.spec_from_file_location("sync_catalog", Path(__file__).with_name("sync-connector-catalog.py"))
catalog = importlib.util.module_from_spec(spec)
spec.loader.exec_module(catalog)


def listing(n, url=None, *, status="active", latest=True, protocol="streamable-http"):
    return {"_meta": {catalog.OFFICIAL: {"status": status, "isLatest": latest}},
            "server": {"name": f"org.example/service-{n}", "title": f"App {n}", "description": "Tool search",
                       "remotes": [{"type": protocol, "url": url or f"https://tools.example/app/{n}"}]}}


def page(entries, cursor=None):
    return {"servers": entries, "metadata": {"count": len(entries), "nextCursor": cursor}}


class CatalogSyncTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.output = Path(temp.name) / "public.json"
        guard = patch.object(catalog.http.client, "HTTPSConnection", side_effect=AssertionError("No network"))
        guard.start()
        self.addCleanup(guard.stop)

    def sync(self, *pages):
        with patch.object(catalog, "fetch", side_effect=pages) as fetch:
            count = catalog.sync(self.output)
            self.assertEqual(fetch.call_count, len(pages))
            return count

    def test_large_directory_stable_ids_and_repeat_publish(self):
        pages = [page([listing(n) for n in range(i*50, (i+1)*50)], f"next-{i}") for i in range(20)]
        pages.append(page([listing(1000),listing(1001)]))
        self.assertEqual(self.sync(*pages), 1002)
        rows = json.loads(self.output.read_bytes())
        self.assertEqual(len({row["id"] for row in rows}),1002)
        self.assertIn("org.example/service-1000", rows[1000]["description"])
        self.assertTrue(all(row["id"].startswith("mcp-") and len(row["id"])<=100 for row in rows))
        self.assertEqual(self.sync(page([listing(1000)])),1)
        self.assertEqual(rows[1000]["id"],json.loads(self.output.read_bytes())[0]["id"])

    def test_skip_bundled_duplicates_and_incompatible_services(self):
        bundled = json.loads(catalog.BUNDLED.read_bytes())[0]["endpoint"]
        self.assertEqual(1,self.sync(page([
            listing(1), listing(2,"https://TOOLS.example:443/app/1"),listing(3, bundled),
            listing(4,status="deleted"),listing(5,latest=False),listing(6,protocol="sse")
        ])))
        self.assertEqual(json.loads(self.output.read_bytes())[0]["publisher"], "org.example/service-1")

    def test_unsafe_urls(self):
        for raw in ("http://tools.example/mcp","https://127.0.0.1", "https://[::1]", "https://localhost",
                    "https://m.local", "https://a.internal", "https://m.localhost", "https://user:pass@a.example/mcp",
                    "https://a.example?secret=1", "https://a.example/#x", "https://a.example:0",
                    "https://a.example:99999","https://a.example/a/../b","https://a.example/a//b",
                    "https://a.example/path%2fsecret", "https://a.example/{tenant}", "https://a.example/\nabc",
                    "https://a.example/\\host","https://0x7f000001", "https://a..example"):
            with self.subTest(raw=raw):
                self.assertIsNone(catalog.endpoint(raw))
        self.assertEqual(catalog.endpoint("https://a.example:7443/v2/mcp"), "https://a.example:7443/v2/mcp")

    def test_abnormal_second_page_keeps_every_byte(self):
        self.sync(page([listing(1)]))
        original = self.output.read_bytes()
        for item in [TimeoutError(), {}, {"servers":[]}, page([listing(3)],"repeat"),page([], "nonterminal"),
                     {"servers":[listing(3)],"metadata":{"count":2}},page([{"server":{}}])]:
            with self.subTest(page=item), self.assertRaises((OSError,KeyError,ValueError)):
                self.sync(page([listing(2)],"repeat"),item)
            self.assertEqual(original,self.output.read_bytes())
        with self.assertRaises(ValueError):
            self.sync(page([]))
        self.assertEqual(original,self.output.read_bytes())

    def test_unowned_modified_or_symlink_target_is_preserved(self):
        self.sync(page([listing(1)]))
        for content in (self.output.read_bytes().replace(b"App 1",b"Other"), b"[]", b'[{"id":"other"}]', b"not-json"):
            self.output.write_bytes(content)
            with self.assertRaises(ValueError):
                self.sync(page([listing(2)]))
            self.assertEqual(content,self.output.read_bytes())
        other = self.output.with_name("private.json")
        self.output.rename(other)
        self.output.symlink_to(other)
        with self.assertRaises(ValueError):
            self.sync(page([listing(2)]))
        self.assertTrue(self.output.is_symlink())
        self.assertEqual(other.read_bytes(),b"not-json")

    def test_concurrent_write_is_not_replaced(self):
        def updated(_):
            self.output.write_text("other")
            return page([listing(2)])
        with patch.object(catalog, "fetch", side_effect=updated), self.assertRaises(FileExistsError):
            catalog.sync(self.output)
        self.assertEqual(self.output.read_text(),"other")

    def test_only_registry_and_opaque_cursor_no_redirects(self):
        cursor = "https://forbidden.example/?query=secret&other=1"
        with patch.object(catalog.http.client,"HTTPSConnection") as conn:
            response = io.BytesIO(json.dumps(page([listing(5)])).encode())
            response.status = 200
            response.length = len(response.getvalue())
            client = conn.return_value
            client.getresponse.return_value = response
            self.assertEqual(catalog.fetch(cursor), page([listing(5)]))
            conn.assert_called_once_with("registry.modelcontextprotocol.io",timeout=20)
            method, target = client.request.call_args.args
            self.assertEqual(method, "GET")
            self.assertEqual(client.request.call_args.kwargs, {"headers":{"Accept":"application/json"}})
            self.assertEqual(urlsplit(target).path,"/v0.1/servers")
            self.assertEqual(parse_qs(urlsplit(target).query),{"cursor":[cursor], "version":["latest"], "limit":["50"]})
            for status in (302, 429, 503):
                bad = io.BytesIO()
                bad.status = status
                client.getresponse.return_value = bad
                with self.assertRaises(ValueError):
                    catalog.fetch(None)
            self.assertEqual(client.request.call_count, 4)


if __name__ == "__main__":
    unittest.main()
