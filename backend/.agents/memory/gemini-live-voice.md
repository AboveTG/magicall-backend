---
name: Gemini Live character voices
description: The user-approved real-time voice approach and stable vocal identities for MagiCall characters.
---

Use Gemini Live API for real-time character conversations, with `gemini-3.8-live` as the stable low-latency Live model. Keep post-call transcript analysis on the separate `gemini-3.8-flash` model.

Maintain explicit voice identities: Santa uses Gacrux with Algenib as the similar fallback; the Tooth Fairy uses Aoede with Despina as fallback; the Easter Bunny uses Puck with Laomedeia as fallback. Never fall back to Gemini's default voice. Live audio input is raw PCM16 mono at 16 kHz; output is raw PCM16 mono at 24 kHz.

**Why:** The user selected Gemini Live API and requires fictional characters to retain distinct, consistent vocal tones.

**How to apply:** Keep primary/fallback voice mappings per character, confirm the selected voice in the WebSocket `ready` message, and treat the Live model separately from post-call report analysis.

Do not treat Gemini Live's `generationComplete` as equivalent to `turnComplete`. For audio turns, generation can finish before playback finishes and the explicit turn-complete signal arrives.

**Why:** A real audio round-trip produced a `generationComplete` event several seconds before `turnComplete`; conflating them would end the client turn while final audio was still being delivered.

**How to apply:** Forward `turn_complete` only on Gemini's `turnComplete` signal; do not mark the client turn finished on `generationComplete` alone.
