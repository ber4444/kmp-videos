# Choosing the speech engine for captions

Apollo Videos shows live captions. This folder holds the tests that chose the speech engine behind
them. They played the same 21 clips of the app's own kind of audio to **Deepgram** and **Soniox** at
real speed, and compared the captions with transcripts a person had checked. The app uses Soniox v6.

| Engine | Words wrong | Special terms caught | Typical delay |
|---|---:|---:|---:|
| Deepgram Nova-3 | 27.6% | 12 of 24 | **1.4 s** |
| Soniox v5 | 22.8% | 14 of 24 | 5.8 s |
| **Soniox v6** | **19.9%** | **15 of 24** | 6.1 s |

- **Soniox is more accurate.** v6 beat Deepgram on 18 of 21 clips.
- **Deepgram is faster.** Soniox takes about 4 seconds longer to settle on the final words.
- **Newer isn't better everywhere.** Soniox v6 may be better than v5 on live audio, though that gap
  could be chance, and it is worse on whole files.
- **This picks an engine for this app, not in general.** The clips are a minute long each and come
  from one organization.

## What else the tests settled

- **Give the engine the special words in advance.** With the app's list of 49 terms, the average
  clip went from 24.2% of its words wrong to 20.5% (Soniox v5, whole files). An early version of the
  test never sent the list, so its report called the list worthless.
- **Don't add a second vendor for translation.** It first looked about 20 points better out of 100,
  mostly because the same vendor had also written the answer key. With a different engine the lead
  was 3 points in Hungarian and 5 in Russian, too little to pay for.
- **Keep captions in the cloud.** Two on-device engines, run on their own on a Pixel 7a, were fast
  enough but got nearly half the words wrong. The full reasoning is in
  [ADR 0001](../docs/adr/0001-cloud-streaming-asr-for-live-captions.md).
- **Reject a test that isn't valid.** In one run the source videos had been replaced, so the
  recordings no longer matched the checked transcripts. Its scores were thrown out, and the tool now
  checks for a match before it spends any money.

## Try it

The audio and transcripts are private, so [`examples/demo`](examples/demo/README.md) has invented
data. It runs offline and needs no API keys. CI runs the harness's own tests on every pull request,
also offline.

[METHODOLOGY.md](METHODOLOGY.md) has the statistics behind these results, what each score means, and
how to run the harness.
