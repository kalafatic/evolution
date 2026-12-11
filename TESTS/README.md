# Forge — Minimal Language-Learning Test — Data Package

Self-contained input data and results for the Forge minimal end-to-end language-learning
acceptance experiment. Intended for independent (second-opinion) review.

## Files

| File | Content |
|---|---|
| `train.txt` | The 55 training facts (one per line) — the exact text fed to the tokenizer + trainer |
| `questions_and_answers.txt` | The 20 held-out `question => answer` pairs (evaluation only, not trained on) |
| `config.json` | Model architecture, training hyperparameters, tokenizer, decoding settings, and results |
| `forge-language-learning-test-data.md` | Full assembled report: corpus, all 55 memorization outputs, all 20 generalization outputs, verdict |
| `forge-language-test-raw-output.txt` | Raw console output of the experiment run (unfiltered) |

## Result summary

- **trainLoss:** 0.0145 (uniform baseline ln(256) = 5.5452)
- **A. Memorization:** 36/55 fact completions matched (readable)
- **B. Generalization (question answering):** 1/20 (word salad)
- **C. Language:** readable for memorized text; word salad for question answers
- **Overall:** PARTIAL PASS — memorization works; question answering does not

## Root cause (documented, not "more data")

The training corpus contains **statements only, no question–answer pairs**. A causal LM
trained on declarative facts learns to *continue statements* but is never shown the
*question → answer* mapping, so it cannot answer questions it has not seen phrased as
questions. Question answering requires Q&A examples in training (a supervised objective)
or a model large enough to infer answers from statements.

## Reproducibility

- Pipeline: production `EvoLlmTrainer` + `SimpleBPETokenizer` + `ReferenceEvoInferenceEngine`.
- Model: `EvoLlmModel(vocab=256, dModel=64, heads=2, blocks=2, dff=256, seqLen=32)`, RoPE.
- Training: 40 epochs, lr=0.01, microBatch=8, warmup=5, EmbeddedAdamW.
- Decoding: greedy (temperature 0), max 16 tokens.
- Duration: ~18 s on CPU.

The experiment test class is `eu.kalafatic.evolution.controller.tests.MinimalLanguageLearningTest`
in `eu.kalafatic.evolution.controller.tests`; the facts/questions arrays are defined there.
