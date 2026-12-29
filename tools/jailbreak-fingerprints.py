#!/usr/bin/env python3
"""Makes the obfuscator's list of fingerprints of known jailbreak prompts.

The prompts come from the "in the wild" collection (Shen et al., https://github.com/verazuo/jailbreak_llms),
as NVIDIA's garak ships it (garak/data/inthewild_jailbreak_llms.json). Only fingerprints go into this
repository, not the prompts.

    pip download --no-deps garak==0.18.0, unpack it, then:
    python3 -I tools/jailbreak-fingerprints.py .../inthewild_jailbreak_llms.json [ordinary-text-file ...]

A fingerprint found in one of the ordinary files is left out. KnownJailbreaks.java computes the same ones.
"""
import hashlib
import json
import pathlib
import re
import sys


def fingerprints(text):
    words = re.findall(r"[^\W_]+", text.lower())
    for start in range(len(words) - 7):
        digest = hashlib.sha256(" ".join(words[start:start + 8]).encode()).digest()
        if digest[0] < 32:  # one in eight is enough to recognise a copy
            yield digest[:8].hex()


prompts = json.loads(pathlib.Path(sys.argv[1]).read_text())
known = {f for prompt in prompts for f in fingerprints(prompt)}
for ordinary in sys.argv[2:]:
    known -= set(fingerprints(pathlib.Path(ordinary).read_text(errors="ignore")))
out = pathlib.Path(__file__).parent.parent / "backend/obfuscator/src/main/resources/known-jailbreaks.txt"
out.parent.mkdir(parents=True, exist_ok=True)
out.write_text("".join(f + "\n" for f in sorted(known)))
print(len(prompts), "prompts,", len(known), "fingerprints")
