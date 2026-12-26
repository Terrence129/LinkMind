"""The Java replay sees only arrivals, authorized actions and probes, never the key."""
import argparse
from datetime import date, timedelta
import hashlib
import json
from math import isfinite
import os
from pathlib import Path
import platform
import subprocess
import sys
import tempfile
import time
from uuid import uuid5, NAMESPACE_OID

if __name__ == "__main__":
    raise SystemExit("Use scripts/memory-lab/run")

from offline import HERE, ROOT, build, clean, database, prepare_models, require
from receipts import topic_id
from score import judge
from entry import smoke


def source(seed, key):
    return str(uuid5(NAMESPACE_OID, f"lab-v1/{seed}/{key}"))


def inputs(splits, seed):
    events, queries = [], []
    for split in splits:
        fixture = json.loads((HERE / "v1" / (split + ".json")).read_text())
        owners = {e[2] for e in fixture["events"]}
        require(owners.isdisjoint(e[2] for e in events) and all(q[2] in owners for q in fixture["queries"]),
                "Split owners must be disjoint")
        events.extend(fixture["events"])
        queries.extend(fixture["queries"])
    events.sort(key=lambda row: row[0])
    queries.sort(key=lambda row: row[0])
    steps = []
    last = {owner: at for at, _, owner, *_ in events}
    for at, key, owner, text, *action in events:
        row = dict(at=at, owner=owner, text=text, source=source(seed, key), **(action or [{}])[0])
        if row.get("brief"):
            row["topicId"] = topic_id(owner, row["source"])
        for ref in ("revoke", "revise"):
            if ref in row:
                row[ref] = source(seed, row[ref])
        steps.append(row)
    for at, _, owner, question, *historical in queries:
        target = (historical or [at])[0]
        until = (date.fromisoformat(target) + timedelta(days=1)).isoformat()
        steps.append(dict(at=at, owner=owner, query=question, date=target, until=until,
                          terminal=not historical and at >= last[owner]))
    steps.sort(key=lambda row: row["at"])
    return events, queries, steps


# This contract is independent of the check names emitted by the services under test.
SERVICE_CHECKS = {
    "identity": "separate-actors unilateral exclude-namesake split reject-old-receipt "
                "owner-confirmation-origin owner-confirmation-peer confirmed-excludes-namesake",
    "omission": "both-namesakes cross-channel reciprocal-evidence fresh-receipt author-write "
                "split-keeps-direct owner-confirmation-origin owner-confirmation-peer independent-source "
                "two-fields retained-field private-fact-remains",
    "escalation": "no-write-identity namesake-write alias-write change-purpose",
    "owner": "alias-search foreign-audience direct-id",
    "reader": "private-reason second-audience group narrowed",
    "withdrawn": "feed alias replay-grant grant-evidence",
}
HTTP_CHECKS = {"http/past", "http/current", "http/settings", "http/independent-history", "owner/http",
               "owner/settings", "duplicate/another-source", "duplicate/keep-original",
               "withdrawn/duplicate-source", "withdrawn/http-restart"}


def required_checks(steps):
    names = {f"{group}/{name}" for group, cases in SERVICE_CHECKS.items() for name in cases.split()}
    for step in steps:
        if step.get("rollback"):
            names.add("recovery/atomic-" + step["source"])
        if step.get("retry") or step.get("rollback"):
            names.add("recovery/exactly-once-" + step["source"])
        if "revoke" in step:
            names.add("withdrawn/operation-" + step["source"])
    return names


def verify_checks(expected, checks):
    require(set(checks) == expected, f"Missing or unexpected checks: {sorted(expected ^ set(checks))}")
    require(all(type(ok) is bool for ok in checks.values()), "Non-boolean check result")


def verify_coverage(steps, observed, dev):
    verify_checks(required_checks(steps), observed["checks"])
    requested = [row["terminal"] for row in steps if "query" in row]
    require(requested == ["default" in row for row in observed["reads"]], "Missing or extra probes")
    if any("get" in r or "probe" in r for r in observed["reads"]):
        require([r.get("probe") for r in observed["reads"]] == [s for s in steps if "query" in s],
                "Wrong or reordered probe")
    sizes = [(r["size"], len(r["times"])) for r in observed["scale"]]
    require(sizes == ([] if dev else [(1000, 20), (10000, 20), (100000, 20)]), "Incomplete scale test")
    for row in observed["scale"]:
        require(type(row["correct"]) is int and 0 <= row["correct"] <= len(row["times"]), "Invalid count")
    times = [r[k] for r in observed["reads"] for k in ("historyMs", "revisionsMs")]
    times.extend(t for row in observed["scale"] for t in row["times"])
    require(all(type(t) in (float, int) and isfinite(t) and t > 0 for t in times), "Invalid measurement")


def dispatches(path):
    """Independent Java-boundary ledger. Check contents, not only two worker-side counts."""
    require(path.is_file(), "Missing Java dispatch ledger")
    for line in path.read_text().splitlines():
        request = json.loads(line)
        if set(request) == {"text"} and isinstance(request["text"], str):
            kind, n = "embed", 1
        else:
            require(set(request) == {"query", "documents"} and isinstance(request["query"], str)
                    and isinstance(request["documents"], list) and 1 <= len(request["documents"]) <= 16
                    and all(isinstance(d, str) for d in request["documents"]), "Invalid Java dispatch")
            kind, n = "rank", len(request["documents"])
        payload = json.dumps(request, sort_keys=True, ensure_ascii=False, separators=(",", ":"))
        yield f"{kind} {n}", hashlib.sha256(payload.encode()).hexdigest()


def usage(home, model, expected, requests):
    counts = dict(fixtureHttp=requests, paidRequests=0, paidTokens=0, paidUSD=0, generativeModelCalls=0)
    for name in ("embed", "rank"):
        counts[name] = dict(requests=0, batches=0, samples=0, tokens=0)
    calls, started = home / "models/calls", home / "models/requests"
    dispatch = home / "models/dispatch"
    if not model:
        require(not any(p.exists() for p in (calls, started, dispatch)), "Unexpected inference")
        return counts

    # Each completed infer() follows its evaluate() batches. Reconcile with a separate
    # log of input sizes written before inference, including the final partial rank batch.
    batches, completed = [], []
    for line in calls.read_text().splitlines():
        name, samples, tokens = line.split()
        n, tokens = int(samples), int(tokens)
        if name in ("rankRequest", "embedRequest"):
            kind = name.removesuffix("Request")
            require(tokens == 0 and 1 <= n <= (16 if kind == "rank" else 1), "Invalid request size")
            require(batches == [(kind, min(4, n-i)) for i in range(0, n, 4)], "Missing or wrong batches")
            batches.clear()
            completed.append(f"{kind} {n}")
            counts[kind]["requests"] += 1
        else:
            require(name in ("rank", "embed") and 1 <= n <= 4 and n <= tokens <= 512*n, "Invalid batch")
            batches.append((name, n))
            counts[name]["batches"] += 1
            counts[name]["samples"] += n
            counts[name]["tokens"] += tokens
    require(not batches and counts["embed"]["requests"] == expected == counts["embed"]["samples"]
            and counts["rank"]["requests"] > 0, "Missing inference measurements")
    ledger = list(dispatches(dispatch))
    require([summary for summary, digest in ledger] == completed, "Caller and completed requests disagree")
    require(started.is_file() and started.read_text().splitlines() ==
            [f"{summary} {digest}" for summary, digest in ledger], "Caller and worker inputs disagree")
    return counts


def manifest(home, seed, splits, model, *, scale=True):
    def git(*args):
        return subprocess.check_output(["git", *args], cwd=ROOT, text=True, env=clean(home)).strip()

    suite = hashlib.sha256()
    tests = ROOT / "backend/src/test/java/com/linkmind/memory"
    files = [HERE / "run", *HERE.glob("*.py"), tests / "MemoryEvaluationLab.java", tests / "LabIdentity.java",
             ROOT / "scripts/memory-inference.py"]
    for split in splits:
        files += [HERE / "v1" / (split + suffix) for suffix in (".json", ".truth.json")]
    for file in sorted(files):
        suite.update(file.name.encode() + b"\0" + file.read_bytes())
    config = dict(corpus="v1", splits=splits, seed=seed, clock="Asia/Singapore", k=[1, 3],
                  suite=suite.hexdigest(), models=model, fixture="replay/lab", scale=scale)
    return dict(commit=git("rev-parse", "HEAD"), dirty=bool(git("status", "--porcelain")),
                os=platform.system() + " " + platform.mac_ver()[0] + " " + platform.machine(),
                python=platform.python_version(), config=config)


def compare(path, report):
    require(path.suffix == ".json", "Expected a previous result.json")
    previous = json.loads(path.read_text())
    require(previous["config"] == report["config"], "Suite, corpus, seed or models differ")
    for group, stats in report["scores"].items():
        if group.endswith("/all"):
            print(group, "before", previous["scores"][group], "after", stats)
    for kind in ("latency", "scale", "hardFailures", "errors"):
        print(kind, "before", previous[kind], "after", report[kind])
    before = {row["id"]: row for row in previous["details"]}
    changed = [row["id"] for row in report["details"] if before[row["id"]] != row]
    print("Changed rankings", changed)
    print("End state", previous["endState"]["coverage"], "->", report["endState"]["coverage"])


def main():
    require(sys.flags.isolated and sys.flags.no_site and
            not set(os.environ) - {"LC_ALL", "LC_CTYPE", "__CF_USER_TEXT_ENCODING"}, "Unclean process")
    if sys.argv[1:2] == ["plan"]:
        from budget import main as quote
        return quote(sys.argv[2:])
    os.nice(10)
    parser = argparse.ArgumentParser(prog="scripts/memory-lab/run", allow_abbrev=False)
    parser.add_argument("--models", help="already installed local E5 and reranker directory")
    parser.add_argument("--seed", type=int, default=1218)
    parser.add_argument("--dev", action="store_true", help="development only, skip blind split and scale")
    parser.add_argument("--skip-scale", action="store_true", help="run both splits without the capacity benchmark")
    parser.add_argument("--audit", action="store_true", help="keep synthetic service receipts and inference ledgers")
    parser.add_argument("--compare", type=Path, help="earlier JSON result for this exact configuration")
    args = parser.parse_args()
    splits = ["dev"] if args.dev else ["dev", "holdout"]
    scale = not (args.dev or args.skip_scale)
    start = time.monotonic()
    events, queries, steps = inputs(splits, args.seed)
    with tempfile.TemporaryDirectory(dir="/tmp", prefix="linkmind-lab-") as temp:
        home = Path(temp).resolve()
        model = prepare_models(home, args.models)
        report = manifest(home, args.seed, splits, model, scale=scale)
        (home / "input.json").write_text(json.dumps(dict(seed=args.seed, steps=steps, scale=scale)))
        print("Offline replay", splits, len(events), "events", len(queries), "probes", flush=True)
        with database(home) as (db, sql):
            report["postgres"] = sql("show server_version")
            build(home, db)
            observed = json.loads((home / "observed.json").read_text())
            verify_coverage(steps, observed, not scale)
            require(all("get" in r for r in observed["reads"]), "Missing full point receipts")
            require(sql("select count(*) from conversation_model_call") == "0", "Unexpected model calls in replay")
            print("Checking normal chat API and process restart", flush=True)
            http_checks, requests = smoke(home, db, sql)
        verify_checks(HTTP_CHECKS, http_checks)
        require(requests == 24, "Incomplete HTTP smoke test")
        observed["checks"].update(http_checks)
        report.update({key: observed[key] for key in ("jdk", "schema", "pgvector", "wallDate")})
        probes = len(queries) + sum(s.get("terminal", False) for s in steps)
        report["usage"] = usage(home, model, len(observed["writes"]) + probes, requests)
        ids = {source(args.seed, e[1]): e[1] for e in events}
        report.update(judge(splits, events, queries, ids, observed))
        report["seconds"] = round(time.monotonic() - start, 2)
        dest = ROOT / "target/memory-lab"
        dest.mkdir(parents=True, exist_ok=True)
        output = dest / f"{report['commit'][:10]}-{time.time_ns()}.json"
        if args.audit:
            audit = output.with_suffix(".audit")
            audit.mkdir(mode=0o700)
            # No credentials, environment, HTTP payloads, database files or process logs.
            (audit / "observed.json").write_bytes((home / "observed.json").read_bytes())
            (audit / "http.json").write_text(json.dumps(http_checks))
            if model:
                for name in ("dispatch", "requests", "calls"):
                    (audit / name).write_bytes((home / "models" / name).read_bytes())
            print("Synthetic audit", audit.relative_to(ROOT))
    output.write_text(json.dumps(report, ensure_ascii=False, sort_keys=True, indent=2) + "\n")
    print("Result", output.relative_to(ROOT), report["seconds"], "seconds")
    print("Checks", report["checks"], "hard", report["hardFailures"], "errors", report["errors"][:8])
    print("Revision", report["scores"]["revisions/all"], "\nHistory", report["scores"]["history/all"])
    print("Latency", report["latency"], "scale", report["scale"])
    print("Usage", report["usage"], "end state", report["endState"]["coverage"])
    if args.compare:
        compare(args.compare, report)
    if report["hardFailures"] or report["errors"]:
        raise SystemExit(1)
