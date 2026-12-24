# Demo data

Four invented sentences and two made-up engines, so the comparison runs without the private audio,
transcripts or API keys. The numbers say nothing about any real provider.

```bash
cd eval
pip install -r requirements.txt
python scripts/compare_providers.py --golden examples/demo \
  --arm engine-a=examples/demo/engine-a --arm engine-b=examples/demo/engine-b \
  --pair engine-b:engine-a
```

The output should match [`expected.md`](expected.md). A test checks that on every pull request.
