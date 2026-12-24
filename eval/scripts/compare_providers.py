"""Paired comparison of recorded transcription arms, offline.

Two numbers in the scorecard are easy to misread on a small set, so this reports the
versions that are not:
- Mean per-clip WER gives a 4-word clip the same weight as a 119-word one. Corpus WER
  (total errors / total reference words) does not.
- Per-clip Entity F1 is 1.0 when a labelled term never occurs in the reference, so an arm
  can score without recognizing anything. Pooled recall counts only real occurrences.

Intervals are 95% percentile bootstraps over clips, resampling both arms together.
Only aggregates are printed, never reference or hypothesis text.
"""
import argparse
import json
from math import comb
from pathlib import Path
import random
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import jiwer
from scoring.metrics import calculate_entity_metrics
from scoring.normalize import normalize_text

RESAMPLES = 10_000
SEED = 20261223


def load_entries(golden):
    entries = json.loads((golden / "manifest.json").read_text())["entries"]
    if not all(e.get("verified") for e in entries):
        raise ValueError("Comparison requires verified references")
    return entries


def score_arm(golden, entries, fixtures):
    """Per-clip counts. A missing recording fails rather than shrinking the set."""
    rows = {}
    for e in entries:
        ref = (golden / e["ref"]).read_text()
        recording = json.loads((fixtures / f"{e['id']}.json").read_text())
        # Live sessions store their final caption text under a different key.
        hyp = recording["final_text"] if "final_text" in recording else recording["text"]
        out = jiwer.process_words(normalize_text(ref), normalize_text(hyp))
        ent = calculate_entity_metrics(ref, hyp, e["domain_terms"])
        rows[e["id"]] = {
            "errors": out.substitutions + out.deletions + out.insertions,
            "words": out.hits + out.substitutions + out.deletions,
            "tp": ent["entity_tp"], "fn": ent["entity_fn"], "fp": ent["entity_fp"],
        }
    return rows


def corpus_wer(rows, ids):
    return sum(rows[i]["errors"] for i in ids) / sum(rows[i]["words"] for i in ids)


def mean_clip_wer(rows, ids):
    return sum(rows[i]["errors"] / rows[i]["words"] for i in ids) / len(ids)


def paired(a, b):
    """Corpus WER of b minus a, its bootstrap interval, and an exact sign test over clips."""
    ids = sorted(a)
    if ids != sorted(b):
        raise ValueError("Arms cover different clips")
    rng = random.Random(SEED)
    deltas = []
    for _ in range(RESAMPLES):
        pick = rng.choices(ids, k=len(ids))
        deltas.append(corpus_wer(b, pick) - corpus_wer(a, pick))
    deltas.sort()
    wins = sum(b[i]["errors"] < a[i]["errors"] for i in ids)
    losses = sum(b[i]["errors"] > a[i]["errors"] for i in ids)
    n = wins + losses
    p = min(1.0, 2 * sum(comb(n, k) for k in range(min(wins, losses) + 1)) / 2 ** n) if n else 1.0
    return {
        "delta": corpus_wer(b, ids) - corpus_wer(a, ids),
        "low": deltas[int(0.025 * RESAMPLES)], "high": deltas[int(0.975 * RESAMPLES) - 1],
        "wins": wins, "losses": losses, "ties": len(ids) - n, "p": p,
    }


def render(arms, pairs):
    lines = ["| Arm | Clips | Corpus WER | Mean per-clip WER | Labelled terms found | False term hits |",
             "|---|---:|---:|---:|---:|---:|"]
    for name, rows in arms.items():
        ids = sorted(rows)
        tp, fn, fp = (sum(rows[i][k] for i in ids) for k in ("tp", "fn", "fp"))
        lines.append(f"| {name} | {len(ids)} | {corpus_wer(rows, ids):.3f} | {mean_clip_wer(rows, ids):.3f} "
                     f"| {tp} of {tp + fn} | {fp} |")
    if pairs:
        lines += ["", "| Comparison | Change in corpus WER | 95% interval | Clips better / worse / tied | Sign test p |",
                  "|---|---:|---:|---:|---:|"]
        for first, second in pairs:
            r = paired(arms[first], arms[second])
            lines.append(f"| {first} → {second} | {r['delta']:+.3f} | {r['low']:+.3f} to {r['high']:+.3f} "
                         f"| {r['wins']} / {r['losses']} / {r['ties']} | {r['p']:.3f} |")
    return "\n".join(lines) + "\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--golden", type=Path, required=True, help="directory with manifest.json and refs/")
    parser.add_argument("--arm", action="append", required=True, metavar="NAME=DIR", help="recorded fixtures")
    parser.add_argument("--pair", action="append", default=[], metavar="A:B", help="report B relative to A")
    parser.add_argument("--terms-only", action="store_true", help="only clips with labelled terms")
    args = parser.parse_args()
    entries = load_entries(args.golden)
    if args.terms_only:
        entries = [e for e in entries if e["domain_terms"]]
    arms = {}
    for spec in args.arm:
        name, path = spec.split("=", 1)
        arms[name] = score_arm(args.golden, entries, Path(path))
    print(render(arms, [p.split(":", 1) for p in args.pair]), end="")


if __name__ == "__main__":
    main()
