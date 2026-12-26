"""Observe actual CPU forward passes and non-padding tokens in the unmodified local worker."""
from pathlib import Path
import runpy
import sys

root = Path(sys.argv[1])
worker = str(root / "worker.py")


def count(frame, event, result):
    if event not in ("call", "return") or frame.f_code.co_filename != worker:
        return
    if frame.f_code.co_name == "infer":
        docs = frame.f_locals["req"].get("documents")
        name, n = ("embed", 1) if docs is None else ("rank", len(docs))
        if event == "call":
            with (root / "requests").open("a") as log:
                print(name, n, file=log)
        elif result is not None:
            with (root / "calls").open("a") as log:
                print(name + "Request", n, 0, file=log)
    elif event == "return" and frame.f_code.co_name == "evaluate":
        if result is None:
            raise RuntimeError("Inference failed")
        mask = result[1]
        kind = "rank" if isinstance(frame.f_locals["pairs"][0], tuple) else "embed"
        with (root / "calls").open("a") as log:
            print(kind, len(mask), int(mask.sum()), file=log)


sys.setprofile(count)
runpy.run_path(worker, run_name="__main__")
