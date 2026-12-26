"""Observe actual CPU forward passes and non-padding tokens in the unmodified local worker."""
from pathlib import Path
import runpy
import sys

root = Path(sys.argv[1])
worker = str(root / "worker.py")


def count(frame, event, result):
    if event != "return" or frame.f_code.co_filename != worker:
        return
    if frame.f_code.co_name == "infer":
        with (root / "calls").open("a") as log:
            print("rankRequest" if "documents" in frame.f_locals["req"] else "embedRequest", 0, 0, file=log)
    elif frame.f_code.co_name == "evaluate":
        if result is None:
            raise RuntimeError("Inference failed")
        mask = result[1]
        kind = "rank" if isinstance(frame.f_locals["pairs"][0], tuple) else "embed"
        with (root / "calls").open("a") as log:
            print(kind, len(mask), int(mask.sum()), file=log)


sys.setprofile(count)
runpy.run_path(worker, run_name="__main__")
