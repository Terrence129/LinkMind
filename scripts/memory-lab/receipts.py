"""Independent oracle for v1's single-source, single-fragment, private receipts."""
from datetime import date, datetime, timedelta
from hashlib import md5
import json
from uuid import NAMESPACE_OID, UUID, uuid5

from offline import require

BEGIN, FOREVER = "2025-01-01", "9999-12-31"


# A controlled organizer assigns a distinct topic per promoted source. The read
# side must never decide which owner's topic UUID to expect from a returned row.
def topic_id(owner, uid):
    return str(uuid5(NAMESPACE_OID, f"lab-v1/topic/{owner}/{uid}"))


def exact(actual, expected):
    # JSON equality that never accepts true or 1.0 as a revision number.
    return json.dumps(actual, sort_keys=True) == json.dumps(expected, sort_keys=True)


def identifier(value):
    try:
        return isinstance(value, str) and str(UUID(value)) == value
    except ValueError:
        return False


class Timeline:
    """Replay only arrived proposals. The server allocates IDs, never oracle versions or dates."""
    def __init__(self, sources, ids, writes, withdrawn):
        self.sources, self.writes, self.withdrawn = sources, writes, withdrawn
        self.uid = {k: uid for uid, k in ids.items()}
        self.pending = list(reversed(sources))
        self.versions, self.head, self.ranges = {}, {}, {}
        self.topics = {k: topic_id(owner, self.uid[k])
                       for k, (_, owner, _, opts) in sources.items() if opts.get("brief")}
        self.by_item = {}
        self.revoked = {}

    def advance(self, day):
        while self.pending and self.sources[self.pending[-1]][0] <= day:
            k = self.pending.pop()
            at, owner, _, opts = self.sources[k]
            if opts.get("raw"):
                continue
            if "revoke" in opts:
                prior = opts["revoke"]
                require(prior in self.versions and self.sources[prior][1] == owner, "Bad withdrawal " + k)
                self.revoked[prior] = at
                continue
            write = self.writes[self.uid[k]]
            if "revise" in opts:
                prior = opts["revise"]
                item, base = self.versions[prior]
                require(self.head[item] == base and self.sources[prior][1] == owner, "Bad proposal " + k)
            else:
                item, base = write.get("itemId"), 0
                require(identifier(item) and item not in self.head, "Invalid or reused item " + k)
            revision = base + 1
            require(exact(write, dict(status="SUCCEEDED", itemId=item, revision=revision)), "Bad write " + k)
            self.versions[k] = item, revision
            self.by_item[item, revision] = k
            self.head[item] = revision
            # A finite correction can leave both an earlier and a later piece of the old fact.
            start, end = opts.get("from", at), opts.get("until", FOREVER)
            require(start < end, "Empty proposal " + k)
            spans = [(start, end, k)]
            for left, right, old in self.ranges.get(item, []):
                if right <= start or left >= end:
                    spans.append((left, right, old))
                else:
                    if left < start:
                        spans.append((left, start, old))
                    if right > end:
                        spans.append((end, right, old))
            self.ranges[item] = sorted(spans)

    def verify_final(self, facts):
        actual = {k: [] for k in self.versions}
        for spans in self.ranges.values():
            for start, end, k in spans:
                actual[k].append([start, None if end == FOREVER else end])
        require(not self.pending and actual == facts and self.revoked == self.withdrawn,
                "Proposals disagree with frozen facts or withdrawals")

    def active(self, owner, day):
        return {k for spans in self.ranges.values() for start, end, k in spans
                if start <= day < end and self.sources[k][1] == owner and k not in self.revoked}

    def version(self, start, end, k):
        item, rev = self.versions[k]
        text = self.sources[k][2]
        row = dict(itemId=item, revision=rev, sourceId=self.uid[k], quote=text, statement=text,
                   validFrom=start + "T00:00:00+08:00")
        if end != FOREVER:
            row["validUntil"] = end + "T00:00:00+08:00"
        return row

    def annotations(self, k, lower, target):
        if k not in self.versions:
            return []
        item, version = self.versions[k]
        return [dict(self.version(start, end, other), historicalRevision=version)
                for start, end, other in reversed(self.ranges[item])
                if start <= target and lower < end and self.versions[other][1] > version
                and other not in self.revoked][:3]

    def valid(self, row, k, kind, target, current):
        at, _, text, opts = self.sources[k]
        occurred = opts.get("occurred", at)
        expected = dict(sourceId=self.uid[k], quote=text, sourceVersion=md5(text.encode()).hexdigest(),
                        quoteSpeaker="owner", occurredAt=occurred + "T09:00:00+08:00")
        if kind == "history":
            # Current default searches have no historical cutoff; only their annotations use "now".
            if not current and not BEGIN <= occurred <= target:
                return False
            expected.update(offset=0, fragment=1)
            updates = self.annotations(k, target if current else BEGIN, target)
            if updates:
                expected["laterApplicableRevisions"] = updates
        else:
            if k not in self.versions:
                return False
            item, rev = self.versions[k]
            span = next((s for s in self.ranges[item] if s[2] == k and s[0] <= target < s[1]), None)
            if span is None:
                return False
            expected.update(self.version(*span), state="PUBLISHED", fields={},
                            baseRevision=rev-1, expectedRevision=self.head[item])
            if opts.get("brief"):
                expected.update(topic="日常", topicId=self.topics[k])
        return exact(row, expected)


def envelope(receipt, kind, day):
    """Check every non-row field, including requested windows on completely empty results."""
    current = kind == "default"
    arrays = ("history", "revisions") if current else (("revisions",) if kind == "get" else (kind,))
    if not all(isinstance(receipt.get(k), list) for k in arrays):
        return False
    metadata = {k: v for k, v in receipt.items() if k not in arrays}
    if current:
        try:
            window = receipt["revisionWindow"]
            begin, end = (datetime.fromisoformat(window[k]) for k in ("from", "until"))
            if (begin.date().isoformat() != day or end - begin != timedelta(seconds=1)
                    or begin.utcoffset() != timedelta(hours=8) or end.utcoffset() != begin.utcoffset()):
                return False
            start, until = window["from"], window["until"]
        except (KeyError, ValueError, TypeError):
            return False
    else:
        start = (BEGIN if kind == "history" else day) + "T00:00+08:00"
        until = (date.fromisoformat(day) + timedelta(days=1)).isoformat() + "T00:00+08:00"
    expected = dict(status="SUCCEEDED", revisionWindow={
        "timeZone": "Asia/Singapore", "basis": "current" if current else "requested", "from": start, "until": until})
    if kind != "get":
        expected["searchedSubject"] = "owner"
        if not any(receipt[k] for k in arrays):
            expected["searchFeedback"] = "No match. Absence is unconfirmed."
    return metadata == expected


def unpack(result, items, day, label, errors):
    """Flatten only after auditing the complete Java tool results, including requested item IDs."""
    if set(result) - {"probe", "get", "revisions", "history", "revisionsMs", "historyMs", "default"}:
        errors.append("unexpected-fields/" + label)
    if set(result["get"]) != items:
        errors.append("missing-or-extra-point/" + label)
    state = []
    for item, receipt in result["get"].items():
        if not envelope(receipt, "get", day) or any(r.get("itemId") != item for r in receipt["revisions"]):
            errors.append("point-receipt/" + label)
            continue
        state.extend(receipt["revisions"])
    flattened = dict(state=state, revisionsMs=result["revisionsMs"], historyMs=result["historyMs"])
    if "default" in result:
        flattened["default"] = result["default"]
    for kind in ("revisions", "history"):
        if not envelope(result[kind], kind, day):
            errors.append(f"search-receipt/{label}/{kind}")
        flattened[kind] = result[kind][kind]
    return flattened
