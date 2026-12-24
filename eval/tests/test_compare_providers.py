from pathlib import Path

import pytest

from scripts.compare_providers import corpus_wer, load_entries, paired, render, score_arm

DEMO = Path(__file__).resolve().parents[1] / "examples" / "demo"


def arms():
    entries = load_entries(DEMO)
    return {name: score_arm(DEMO, entries, DEMO / name) for name in ("engine-a", "engine-b")}


def test_demo_matches_the_committed_report():
    assert render(arms(), [("engine-b", "engine-a")]) == (DEMO / "expected.md").read_text()


def test_a_long_clip_outweighs_a_short_one():
    rows = {"short": {"errors": 2, "words": 2}, "long": {"errors": 0, "words": 98}}
    assert corpus_wer(rows, ["short", "long"]) == 0.02


def test_a_term_absent_from_the_reference_earns_nothing():
    # demo-2 is labelled "wisteria" but never says it. Per-clip F1 would call that 1.0.
    row = arms()["engine-a"]["demo-2"]
    assert (row["tp"], row["fn"]) == (0, 0)


def test_identical_arms_show_no_difference():
    a = arms()["engine-a"]
    result = paired(a, a)
    assert (result["delta"], result["low"], result["high"], result["p"]) == (0, 0, 0, 1.0)


def test_sign_test_is_exact():
    a = {str(i): {"errors": 2, "words": 10} for i in range(6)}
    b = {str(i): {"errors": 1, "words": 10} for i in range(6)}
    assert paired(a, b)["p"] == pytest.approx(2 / 2 ** 6)


def test_a_missing_recording_fails(tmp_path):
    with pytest.raises(FileNotFoundError):
        score_arm(DEMO, load_entries(DEMO), tmp_path)


def test_arms_must_cover_the_same_clips():
    a = arms()["engine-a"]
    with pytest.raises(ValueError):
        paired(a, {k: v for k, v in a.items() if k != "demo-1"})
