"""Compare frozen synthetic Chinese queries against production JDBC lexical ranks."""
import argparse
import json
import os
from pathlib import Path
from urllib.request import Request, urlopen

parser = argparse.ArgumentParser()
parser.add_argument("lexical_report", type=Path)
parser.add_argument("output", type=Path)
parser.add_argument("--rewrite-queries", action="store_true",
                    help="Generate alternative search wording from the synthetic questions alone.")
args = parser.parse_args()
cases = json.loads((Path(__file__).resolve().parents[1] /
                    "backend/src/test/resources/memory-chinese-ranking.json").read_text())
lexical = json.loads(args.lexical_report.read_text())
assert [case["query"] for case in cases] == [row["query"] for row in lexical]
documents = [case[key] for case in cases for key in ("fact", "distractor")]
queries = [case["query"] for case in cases]
if args.rewrite_queries:
    request = Request("https://api.openai.com/v1/responses", data=json.dumps({
        "model": os.environ["LINKMIND_OPENAI_MODEL"], "store": False,
        "reasoning": {"effort": "low"},
        "instructions": "A lexical search did not identify the needed facts. Rewrite each user question into a space-separated Chinese search string "
                        "using distinctive words and synonyms likely to occur in an original factual statement. Keep identifiers. "
                        "Return a JSON array of strings in the given order, without Markdown.",
        "input": json.dumps(queries, ensure_ascii=False),
    }).encode(), headers={"Authorization": "Bearer " + os.environ["OPENAI_API_KEY"],
                          "Content-Type": "application/json"})
    with urlopen(request, timeout=120) as response:
        result = json.load(response)
    rewrites = json.loads("".join(part["text"] for item in result["output"]
                          for part in item.get("content", []) if part["type"] == "output_text"))
    assert len(rewrites) == len(queries) and all(isinstance(s, str) and s.strip() for s in rewrites)
    args.output.write_text(json.dumps(dict(zip(queries, rewrites)), ensure_ascii=False, indent=2))
    raise SystemExit(0)
model = "text-embedding-3-small"
request = Request("https://api.openai.com/v1/embeddings", data=json.dumps({
    "model": model, "dimensions": 256, "input": documents + queries,
}).encode(), headers={"Authorization": "Bearer " + os.environ["OPENAI_API_KEY"],
                      "Content-Type": "application/json"})
with urlopen(request, timeout=90) as response:
    result = json.load(response)
vectors = [row["embedding"] for row in sorted(result["data"], key=lambda row: row["index"])]
assert len(vectors) == len(documents) + len(queries)
report = []
for i, row in enumerate(lexical):
    vector = vectors[len(documents) + i]
    dense = sorted(range(len(documents)), key=lambda j: -sum(x*y for x, y in zip(vector, vectors[j])))
    dense = [documents[j] for j in dense]
    ranks = {"lexical": row["lexical"], "dense": dense}
    fusion = {}
    for ranking in ranks.values():
        for rank, doc in enumerate(ranking, start=1):
            fusion[doc] = fusion.get(doc, 0) + 1 / (60 + rank)
    ranks["rrf"] = sorted(fusion, key=lambda doc: -fusion[doc])
    report.append({"query": row["query"], "target": row["target"], "ranks": {
        mode: ordered.index(row["target"]) + 1 if row["target"] in ordered else None
        for mode, ordered in ranks.items()}})
output = {"model": result["model"], "dimensions": 256, "items": len(documents), "cases": report}
args.output.write_text(json.dumps(output, ensure_ascii=False, indent=2))
for group, rows in (("paraphrases", report[:-2]), ("identifiers", report[-2:])):
    for method in ("lexical", "dense", "rrf"):
        ranks = [row["ranks"][method] for row in rows]
        print(group, method, "top1", sum(rank == 1 for rank in ranks), "top3",
              sum(rank is not None and rank <= 3 for rank in ranks), "of", len(ranks))
