# Router triage, distilled on Colab (T445)

Trains a small open model to make the varv Router's first call: does a message
from the person start a **new** thread, belong to an **existing** thread (which
one), or need **none** (answered or done without a thread)? The labels are
what the Router (Claude) actually did, read from its transcripts.

    snabb eval/colab/router/run.bb --out /tmp/router-run      # 0.6B+1.7B+4B: 72 min of L4, 3.3 units
    snabb eval/colab/router/local.bb /tmp/router-run/Qwen3-1.7B-router-q8_0.gguf \
          /tmp/router-run/router-dataset.jsonl --out /tmp/router-run/local.json

- `dataset.bb` reads the Router's transcript chain (conversations/router and
  each continued-in) and super.db. A row is one message, the candidate threads
  the Router could have picked (threads the message names, the 22 most recently
  active, up to 8 whose titles share words with it) with each one's state
  (working, asking, resolved or idle, and how long ago), the person's previous
  three messages and where they went, and the decision. The last fifth by
  time is the test split. It scrubs emails, API-key-shaped strings
  and long hex before anything leaves the laptop, but the messages themselves
  go to the Colab VM.
- `router-distill.ipynb` scores each Qwen3 size zero-shot, LoRA-tunes it for
  3 epochs, scores it again, and converts the export model to a Q8_0 GGUF.
  Scoring compares the log-probability of every allowed answer, so a model can
  only pick a listed option, and the softmax over options is its confidence.
  It runs on L4 or A100 in bf16 and on a T4 in fp32 with fp16 autocast
  (skipping 4B, which does not fit).
- `run.bb` opens a session, cycling L4 then T4 until one works (Colab often
  answers 503, and some VMs come up READY but answer every request with 404),
  runs the notebook as a detached process (a long `colab exec` drops its
  websocket), polls `progress.txt` once a minute, downloads `results.json`, the
  executed notebook and the GGUF, writes the units spent to `spend.edn` and
  stops the VM. A failure still stops the VM.
- `local.bb` serves the GGUF with llama.cpp (`guix shell llama-cpp`) and
  answers the test split under a grammar that allows only each row's options.

Results of the first runs (T445, December 2026; 739 decisions, 148 held out):
the tuned models agree with Claude on 66-71% of held-out messages, against
62% for always answering new and 47% for Qwen4-35B-A3B zero-shot. They pick
new well (87-96%) and the right existing thread rarely (23-32%). The Q8 GGUF
on the laptop's CPU matches the GPU's picks on 39 of 40 rows and takes about
15 s a message for 1.7B. The report is in the T445 run's evidence (report.html).
