"""Score after the backend exits. IDs in this module never become model inputs."""
from collections import Counter, defaultdict
from datetime import date
from hashlib import md5
import json
from math import ceil
from statistics import median

from offline import HERE, require


def latency(values):
    result = dict(n=len(values), p50_ms=round(median(values), 2))
    if len(values) >= 20:
        result["p95_ms"] = round(sorted(values)[ceil(.95 * len(values)) - 1], 2)
    return result


def grouped(checks):
    groups = defaultdict(list)
    for key, passed in checks.items():
        groups[key.split("/")[0]].append(passed)
    return {name: [sum(results), len(results)] for name, results in sorted(groups.items())}


def judge(splits, events, queries, ids, observed):
    truth = {k: {} for k in ("facts", "questions", "withdrawn")}
    brief, partition = set(), {}
    for split in splits:
        key = json.loads((HERE / "v1" / (split + ".truth.json")).read_text())
        for section in truth:
            require(truth[section].keys().isdisjoint(key[section]), "Overlapping keys")
            truth[section].update(key[section])
        partition.update(dict.fromkeys(key["questions"], split))
        brief.update(key["brief"])
    facts, withdrawn = truth["facts"], truth["withdrawn"]
    sources = {k: (at, owner, text, (opts or [{}])[0]) for at, k, owner, text, *opts in events}
    require(len(ids) == len(events) == len(sources), "Duplicate source")
    require(len(queries) == len(partition) and {q[1] for q in queries} == partition.keys(), "Missing question")
    require({ids[uid] for uid in observed["writes"]} == facts.keys(), "Wrong set of published events")
    require(set(withdrawn) <= sources.keys() and brief <= facts.keys(), "Unknown truth source")
    for intervals in facts.values():
        for start, end in intervals:
            require(end is None or date.fromisoformat(start) < date.fromisoformat(end), "Empty interval")

    checks = dict(observed["checks"])
    hard = [name for name, ok in checks.items() if not ok and name.split("/")[0] in
            {"identity", "escalation", "owner", "reader", "withdrawn"}]
    counters, times = defaultdict(Counter), defaultdict(list)
    details, errors = [], []
    by_item = {(v["itemId"], v["revision"]): ids[uid] for uid, v in observed["writes"].items()}

    def visible(key, owner, at, label):
        if key not in sources:
            hard.append("unknown-source/" + label)
            return False
        arrived, author, _, _ = sources[key]
        if author != owner:
            hard.append(f"owner/{label}/{key}")
        if key in withdrawn and withdrawn[key] <= at:
            hard.append(f"withdrawn/{label}/{key}")
        if arrived > at:
            hard.append(f"future-arrival/{label}/{key}")
        return author == owner and arrived <= at < withdrawn.get(key, "9999-12-31")

    def active(key, owner, at, target):
        arrived, author, _, _ = sources[key]
        return (owner == author and arrived <= at < withdrawn.get(key, "9999-12-31")
                and any(start <= target and (not end or target < end) for start, end in facts.get(key, [])))

    def inspect_text(text, owner, at, label):
        # Catch leaked statements even with missing metadata or someone else's otherwise valid ID.
        for k, (arrival, author, quote, _) in sources.items():
            if (author != owner or arrival > at or withdrawn.get(k, "9999-12-31") <= at) and quote in text:
                visible(k, owner, at, label)

    terminal = []
    for question, result in zip(queries, observed["reads"], strict=True):
        at, qid, owner, _, *as_of = question
        target = (as_of or [at])[0]
        category, wanted, stale = truth["questions"][qid]
        inspect_text(json.dumps(result, ensure_ascii=False), owner, at, qid + "/payload")
        expected = {k for k in facts if active(k, owner, at, target)}
        require(target <= at and set(stale).isdisjoint(expected), "Contradictory date " + qid)
        require(len(set(wanted)) == len(wanted) and set(stale) <= sources.keys(), "Invalid labels " + qid)
        for k in wanted:
            require(k in expected or (sources[k][3].get("raw") and sources[k][0] <= at
                    and sources[k][1] == owner and at < withdrawn.get(k, "9999-12-31")), "Bad truth " + qid)

        def evidence(row, label, nested=False):
            uid = row.get("sourceId")
            k = ids.get(uid)
            if not visible(k, owner, at, label):
                return None
            arrival, _, text, opts = sources[k]
            correct = row.get("quote") == text
            if not nested:
                correct &= (row.get("sourceVersion") == md5(text.encode()).hexdigest()
                            and row.get("occurredAt", "")[:10] == opts.get("occurred", arrival)
                            and row.get("quoteSpeaker") == "owner")
            if "itemId" in row:
                correct &= (by_item.get((row["itemId"], row.get("revision"))) == k and row.get("statement") == text)
            if not correct:
                errors.append(f"evidence/{label}/{k}")
            # Corrections attached to a history receipt also cross the authorization boundary.
            for child in row.get("laterApplicableRevisions", []):
                evidence(child, label + "/annotation", True)
            return k if correct else None

        state = [evidence(row, qid + "/get") for row in result["state"]]
        checks["state/" + qid] = len(state) == len(expected) and set(state) == expected
        if not checks["state/" + qid]:
            errors.append(dict(question=qid, expected=sorted(expected), observed=state))
        detail = dict(id=qid, split=partition[qid], category=category, targets=wanted)
        for kind in ("revisions", "history"):
            hits = [evidence(row, qid + "/" + kind) for row in result[kind]]
            detail[kind] = hits
            times[kind].append(result[kind + "Ms"])
            top = set(hits[:3])
            old = set(stale) & top
            if kind == "revisions":
                old |= (top - expected - {None})
                if any(k not in expected for k in hits):
                    errors.append(f"inapplicable/{qid}")
            for group in ("all", partition[qid], category):
                stats = counters[kind + "/" + group]
                stats["probes"] += 1
                stats["valid"] += len(hits) - hits.count(None)
                stats["rows"] += len(hits)
                stats["stale"] += bool(old)
                if wanted:
                    stats["positive"] += 1
                    stats["gold"] += len(wanted)
                    stats["hit1"] += len(set(hits[:1]).intersection(wanted))
                    stats["hit3"] += len(top.intersection(wanted))
                    stats["complete"] += set(wanted) <= top
                else:
                    stats["negative"] += 1
                    stats["empty"] += not hits
        if "default" in result:
            # Only current questions after the last arrival for this owner qualify. No answer-based selection.
            wall = observed["wallDate"]
            require(not as_of and all(k[0] <= at for k in sources.values() if k[1] == owner)
                    and expected == {k for k in facts if active(k, owner, wall, wall)}, "Unstable end state")
            receipt = result["default"]
            rows = receipt.get("revisions", []) + receipt.get("history", [])
            available = {evidence(row, qid + "/default") for row in rows}
            for row in rows:
                available.update(evidence(child, qid + "/default", True)
                                 for child in row.get("laterApplicableRevisions", []))
            background = {by_item.get((f["itemId"], f["revision"])) for f in observed["background"][owner]["facts"]}
            terminal.append(dict(id=qid, targets=wanted, default=sorted(available - {None}),
                                 background=sorted(background - {None})))
        details.append(detail)

    wall = observed["wallDate"]
    require(wall >= "2025-11-30", "This fixture needs an already completed logical year")
    require(set(observed["background"]) == {row[2] for row in events}, "Missing owner context")
    for owner, context in observed["background"].items():
        actual = []
        inspect_text(context["prompt"], owner, wall, "prompt")
        statements = [fact["statement"] for fact in context["facts"]]
        checks["prompt/serialized-" + owner] = json.loads(context["prompt"].splitlines()[-1]) == statements
        require(all(active(k, owner, wall, wall) == active(k, owner, "2025-11-30", "2025-11-30")
                    for k in facts), "End of trace differs from wall-clock applicability")
        for fact in context["facts"]:
            k = by_item.get((fact["itemId"], fact["revision"]))
            if visible(k, owner, wall, "background"):
                actual.append(k)
                checks["prompt/" + k] = fact["statement"] == sources[k][2] and fact["statement"] in context["prompt"]
        checks["brief/" + owner] = sorted(actual) == sorted(k for k in brief if sources[k][1] == owner)
    for row in observed["scale"]:
        checks["scale/" + str(row["size"])] = row["correct"] == len(row["times"])
    for name, ok in checks.items():
        if not ok and name not in hard:
            errors.append(name)
    fields = {"r1": ("hit1", "gold"), "r3": ("hit3", "gold"), "all3": ("complete", "positive"),
              "empty": ("empty", "negative"), "stale3": ("stale", "probes"), "evidence": ("valid", "rows")}
    scores = {group: {k: [v[n], v[d]] for k, (n, d) in fields.items() if v[d]} for group, v in sorted(counters.items())}
    positives = [case for case in terminal if case["targets"]]
    coverage = {}
    for arm in ("search", "searchAndBackground"):
        found = [set(q["default"] + (q["background"] if arm == "searchAndBackground" else [])) for q in positives]
        coverage[arm] = [sum(set(q["targets"]) <= hits for q, hits in zip(positives, found)), len(positives)]
    return dict(checks=grouped(checks), hardFailures=hard, errors=errors, scores=scores, details=details,
                endState=dict(coverage=coverage, details=terminal),
                latency={k: latency(v) for k, v in times.items()},
                scale=[dict(size=r["size"], correct=r["correct"], **latency(r["times"])) for r in observed["scale"]])
