"""Only price a proposed run. This command cannot accept credentials, unlock or send a request."""
import argparse
from decimal import Decimal
import json


def main(argv):
    parser = argparse.ArgumentParser(prog="scripts/memory-lab/run plan", allow_abbrev=False)
    parser.add_argument("--provider", choices=("OpenAI", "DeepSeek"), required=True)
    parser.add_argument("--model", required=True)
    for name in ("requests", "input", "output"):
        parser.add_argument("--" + name, type=int, required=True)
    for name in ("input-rate", "output-rate", "ceiling"):
        parser.add_argument("--" + name, type=Decimal, required=True)
    args = parser.parse_args(argv)
    if not args.model.strip() or min(args.requests, args.input, args.output) < 1:
        parser.error("Require a specific model and positive limits")
    if not all(n.is_finite() and n > 0 for n in (args.input_rate, args.output_rate, args.ceiling)):
        parser.error("Specify positive USD rates per million tokens and a USD ceiling")
    total = args.requests * (args.input * args.input_rate + args.output * args.output_rate) / 1_000_000
    print(json.dumps(dict(vars(args), maxInput=args.requests * args.input, maxOutput=args.requests * args.output,
                          estimatedUSD=total, execution="disabled", approved=False), default=str))
    if total > args.ceiling:
        parser.error("Estimate exceeds the proposed USD ceiling")
