# Test audio

16 kHz mono 16-bit PCM WAV, copied from transcribe.cpp's samples
(https://github.com/anomalyco/transcribe.cpp, samples/), the library Hex
runs Parakeet through.

| file | what | expected transcript (test/golden) | licence |
| --- | --- | --- | --- |
| `jfk.wav` | 11.0 s, J. F. Kennedy's inaugural address, 1961 | jfk.txt | public domain |
| `fleurs-en.wav` | 10.56 s, FLEURS en_us test split, id 1904 (https://huggingface.co/datasets/google/fleurs) | fleurs-en.txt | CC-BY-4.0 |
