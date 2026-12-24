# Provider comparison with intervals

Computed offline on 2026-12-23 from the recorded July (Deepgram, Soniox v5) and November 2026
(Soniox v6) runs, with [`scripts/compare_providers.py`](../scripts/compare_providers.py). No
provider was called again.

## Live captions, all 21 clips

Audio streamed at real speed, as the app does it.

| Arm | Clips | Corpus WER | Mean per-clip WER | Labelled terms found | False term hits |
|---|---:|---:|---:|---:|---:|
| Deepgram Nova-3 | 21 | 0.276 | 0.316 | 12 of 24 | 0 |
| Soniox v5 | 21 | 0.228 | 0.309 | 14 of 24 | 0 |
| Soniox v6 | 21 | 0.199 | 0.293 | 15 of 24 | 0 |

| Comparison | Change in corpus WER | 95% interval | Clips better / worse / tied | Sign test p |
|---|---:|---:|---:|---:|
| Deepgram Nova-3 → Soniox v5 | -0.049 | -0.076 to -0.017 | 15 / 5 / 1 | 0.041 |
| Deepgram Nova-3 → Soniox v6 | -0.078 | -0.108 to -0.050 | 18 / 2 / 1 | <0.001 |
| Soniox v5 → Soniox v6 | -0.029 | -0.064 to +0.001 | 12 / 8 / 1 | 0.503 |

**Soniox beats Deepgram on live captions, and the gap is larger than chance.** The difference between
Soniox v5 and v6 could be chance. This table covers accuracy only: Deepgram settles its final words
faster (median 1.4 s, against 5.8 s for v5 and 6.1 s for v6).

## Whole files, all 21 clips

| Arm | Clips | Corpus WER | Mean per-clip WER | Labelled terms found | False term hits |
|---|---:|---:|---:|---:|---:|
| Deepgram Nova-3 | 21 | 0.243 | 0.350 | 10 of 24 | 0 |
| Soniox v5 | 21 | 0.159 | 0.242 | 16 of 24 | 1 |
| Soniox v6 | 21 | 0.184 | 0.268 | 14 of 24 | 0 |

| Comparison | Change in corpus WER | 95% interval | Clips better / worse / tied | Sign test p |
|---|---:|---:|---:|---:|
| Deepgram Nova-3 → Soniox v5 | -0.084 | -0.116 to -0.055 | 20 / 1 / 0 | <0.001 |
| Deepgram Nova-3 → Soniox v6 | -0.059 | -0.090 to -0.033 | 17 / 3 / 1 | 0.003 |
| Soniox v5 → Soniox v6 | +0.024 | +0.011 to +0.036 | 2 / 12 / 7 | 0.013 |

Soniox is ahead of Deepgram here too. On whole files v6 is worse than v5 by more than chance.

## Whole files, the 12 clips with labelled terms, with and without the terms supplied

| Arm | Clips | Corpus WER | Mean per-clip WER | Labelled terms found | False term hits |
|---|---:|---:|---:|---:|---:|
| Deepgram Nova-3 | 12 | 0.332 | 0.503 | 10 of 24 | 0 |
| Deepgram Nova-3 + terms | 12 | 0.300 | 0.448 | 18 of 24 | 4 |
| Soniox v5 | 12 | 0.205 | 0.348 | 16 of 24 | 1 |
| Soniox v5 + terms | 12 | 0.183 | 0.341 | 24 of 24 | 3 |
| Soniox v6 | 12 | 0.233 | 0.378 | 14 of 24 | 0 |
| Soniox v6 + terms | 12 | 0.188 | 0.293 | 23 of 24 | 4 |

| Comparison | Change in corpus WER | 95% interval | Clips better / worse / tied | Sign test p |
|---|---:|---:|---:|---:|
| Deepgram Nova-3 → Deepgram Nova-3 + terms | -0.032 | -0.060 to -0.011 | 7 / 0 / 5 | 0.016 |
| Soniox v5 → Soniox v5 + terms | -0.021 | -0.062 to +0.013 | 6 / 4 / 2 | 0.754 |
| Soniox v6 → Soniox v6 + terms | -0.045 | -0.074 to -0.024 | 10 / 0 / 2 | 0.002 |

Supplying the terms helps Deepgram and Soniox v6. For v5 the change could be chance. Each clip was
given its own labelled terms, so this is the best case and not what the app's fixed glossary gets.
Supplying terms also makes the engines write a term that wasn't said: 3 or 4 times per arm.

## Why these differ from the scorecard's headline

- **Corpus WER** is total errors over total words. The scorecard averages clips, so one 4-word clip
  with a 200% error rate counts as much as a 119-word clip.
- **Labelled terms found** pools real occurrences. The scorecard's per-clip Entity F1 gives 1.0 to a
  clip whose terms never occur in the reference, so read it with care.

## Limits

- 21 one-minute clips from five recordings by one organization, 19 of them clean audio. This picks a
  provider for this app. It isn't a general ranking.
- Clips from the same recording are alike, and the intervals treat them as independent, so the true
  uncertainty is somewhat wider.
- Reference drafts came from where Deepgram and Soniox agreed, and a person resolved the differences.
  An error both engines made could survive in the reference.
- The sign tests are not corrected for running nine of them.
