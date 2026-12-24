import json
import os
import sys

sys.path.insert(0, os.path.abspath(os.path.join(os.path.dirname(__file__), '..')))
import config
from scoring.scorecard import generate_scorecard

def test_scorecard_generation(tmp_path, monkeypatch):
    """
    Runs the scorecard generation offline using fixtures.
    """
    # Tests may replay local fixtures but must not overwrite measured reports.
    monkeypatch.setattr(config, "REPORTS_DIR", str(tmp_path))
    # Allow unverified for testing purposes if references are unverified
    generate_scorecard(allow_unverified=True)
    report_path = os.path.join(config.REPORTS_DIR, "scorecard.md")
    assert os.path.exists(report_path)


def test_scorecard_reports_the_recorded_errors(tmp_path, monkeypatch):
    """The test above passes with no recordings at all, so pin real cells on invented ones."""
    golden, fixtures = tmp_path / "golden", tmp_path / "fixtures"
    golden.mkdir()
    (golden / "clip.txt").write_text("water the garden every single morning before the sun rises")
    (golden / "manifest.json").write_text(json.dumps({"entries": [
        {"id": "clip", "ref": "clip.txt", "domain_terms": [], "conditions": ["clean"], "verified": True}]}))
    for provider, text in (("deepgram", "water the garden every single morning before the sun sets"),
                           ("soniox", "water the garden every single morning before the sun rises")):
        (fixtures / provider).mkdir(parents=True)
        (fixtures / provider / "clip.json").write_text(json.dumps({"text": text, "words": [], "raw_response": {}}))
    monkeypatch.setattr(config, "GOLDEN_DIR", str(golden))
    monkeypatch.setattr(config, "MANIFEST_PATH", str(golden / "manifest.json"))
    monkeypatch.setattr(config, "FIXTURES_DIR", str(fixtures))
    monkeypatch.setattr(config, "REPORTS_DIR", str(tmp_path / "reports"))
    generate_scorecard()
    report = (tmp_path / "reports" / "scorecard.md").read_text()
    assert "| deepgram | 0.100 |" in report
    assert "| soniox | 0.000 |" in report
