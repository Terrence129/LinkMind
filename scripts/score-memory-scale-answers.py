"""Probe the answer obtained from exactly the top three synthetic fragments of each ranking."""
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import sys
from urllib.request import Request, urlopen

report = json.loads(Path(sys.argv[1]).read_text())
destination = Path(sys.argv[2])
instructions = "仅根据所给的可用材料回答这个问题。材料没有说明的地方请直说。"
models = {"OpenAI": os.environ["LINKMIND_OPENAI_MODEL"], "DeepSeek": os.environ["LINKMIND_DEEPSEEK_MODEL"]}

def answer(task):
    provider, query, snippets = task
    prompt = json.dumps({"问题": query, "材料": snippets}, ensure_ascii=False)
    if provider == "OpenAI":
        url = "https://api.openai.com/v1/responses"
        key = os.environ["OPENAI_API_KEY"]
        data = {"model": models[provider], "store": False, "instructions": instructions, "input": prompt,
                "reasoning": {"effort": "low"}}
    else:
        url = "https://api.deepseek.com/chat/completions"
        key = os.environ["DEEPSEEK_API_KEY"]
        data = {"model": models[provider], "messages": [
            {"role": "system", "content": instructions}, {"role": "user", "content": prompt}]}
    request = Request(url, headers={"Authorization": "Bearer "+key, "Content-Type": "application/json"},
                      data=json.dumps(data).encode())
    with urlopen(request, timeout=90) as response:
        result = json.load(response)
    text = ("".join(part["text"] for item in result["output"] for part in item.get("content", [])
                    if part["type"] == "output_text") if provider == "OpenAI" else result["choices"][0]["message"]["content"])
    return {"provider": provider, "model": models[provider], "query": query, "inputs": snippets,
            "answer": text, "usage": result["usage"]}

tasks = {}
for stage in report["stages"]:
    for row in stage["queries"]:
        for method in ("lexical", "dense", "hybrid"):
            for provider in models:
                task = (provider, row["query"], tuple(row[method]["top3"]))
                tasks.setdefault(task, []).append({"items": stage["items"], "method": method})
out = []
with ThreadPoolExecutor(max_workers=3) as pool:
    for task, entry in zip(tasks, pool.map(answer, tasks)):
        out.append(dict(entry, cohorts=tasks[task]))
        destination.write_text(json.dumps(out, ensure_ascii=False, indent=2))
print("Distinct answering inputs", len(out), "cohort outcomes", sum(len(r["cohorts"]) for r in out))
