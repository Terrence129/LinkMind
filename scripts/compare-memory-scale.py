"""Offline ranking comparison on synthetic authorized rows exported by the Java service benchmark."""
import json
import os
import sys
import time
from collections import Counter
from pathlib import Path
from urllib.request import Request, urlopen

source, destination = map(Path, sys.argv[1:])
stages = json.loads(source.read_text())
model = "text-embedding-3-small"
headers = {"Authorization": "Bearer " + os.environ["OPENAI_API_KEY"], "Content-Type": "application/json"}
unique_text = sorted({s for stage in stages for s in [
    *stage["allowed"].values(), *(n["body"] for n in stage["noise"]), *(q["query"] for q in stage["questions"])]})
vectors = {}
embedding_tokens = 0
for start in range(0, len(unique_text), 128):
    batch = unique_text[start:start + 128]
    request = Request("https://api.openai.com/v1/embeddings", headers=headers, data=json.dumps({
        "model": model, "dimensions": 256, "input": batch}).encode())
    with urlopen(request, timeout=90) as response:
        body = json.load(response)
    embedding_tokens += body["usage"]["total_tokens"]
    for row in body["data"]:
        vectors[batch[row["index"]]] = row["embedding"]
report = {"model": model, "distinctEmbeddingTexts": len(vectors), "embeddingTokens": embedding_tokens, "stages": []}
for stage in stages:
    corpus = dict(stage["allowed"])
    for row in stage["noise"]:
        corpus.update((item, row["body"]) for item in row["ids"].split(","))
    assert len(corpus) == stage["total"] - 2
    evaluated = []
    for q in stage["questions"]:
        start = time.perf_counter()
        query = vectors[q["query"]]
        scores = {text: sum(x*y for x, y in zip(query, vectors[text])) for text in set(corpus.values())}
        dense = sorted(corpus, key=lambda i: (-scores[corpus[i]], i))[:12]
        elapsed = (time.perf_counter()-start)*1000
        lexical = [r["id"] for r in q["lexical"]]
        assert all(i in corpus for i in lexical)
        fusion = Counter()
        for ranking in (lexical, dense):
            for pos, item in enumerate(ranking, 1):
                fusion[item] += 1/(60+pos)
        hybrid = sorted(fusion, key=lambda i: (-fusion[i], i))[:12]
        result = {"query": q["query"], "gold": q["gold"], "lexicalMs": q["searchMs"], "denseMs": round(elapsed, 2)}
        for method, order in (("lexical", lexical), ("dense", dense), ("hybrid", hybrid)):
            snippets = [corpus[item] for item in order[:3]]
            matched = set(snippets).intersection(q["gold"])
            result[method] = {"top3": snippets, "recalled": len(matched), "returned": len(snippets),
                              "complete": bool(q["gold"]) and len(matched) == len(q["gold"])}
        evaluated.append(result)
    report["stages"].append({"items": stage["total"], "queries": evaluated})
destination.write_text(json.dumps(report, ensure_ascii=False, indent=2))
