# Granna-Global 📞

**A voice-controlled phone dialer built for Granna — because she should be able to call who she wants, when she wants.**

---

## The Story

Granna is my grandmother, who has been learning to live with Parkinson's, and it's made using her phone really difficult. She was sold one of those "easy" flip phones marketed to elderly and surprised me how little features it actually had to be "assistive" in any sort of way.... if anything it was the opposite which, kindof pissed me off to be honest. it wasnt user friendly at all, had no voice assist, no functions to actually help with the struggles or problem points that anyone i know who arnt the most tech savey might struggle with, and certainly not for anyone dealing with any sort of dissability which i had thought would be their main purpose (especially as thats how its advertised...) nearly impossible to use.

Anyways, sometimes when I get a call from her, I can tell right away she was trying to call someone else as she will reluctantly tell me so while being obviously (and for no good reason) embarrased, and I can tell how much it discourages her. Then the other day when it happened, she asked me if i didnt mind and had a chance to come over and help her call an old friend she went to school with. When I got there she told me she'd been trying to figure out how to call her for months, and wasn't even sure if she was still alive, which was like... yeah too much, so, Granna-Global!

She is more then capable of talking to who she wants when she wants, her independence, dignity, and confidence that she CAN do whatever, as its 2026, and we have the ability to work around and overcome any sort of difficulties, and when we run into ones we are currently incapable of that we do what we can or put forth the effort towards what we want, as every attempt needs a start. She's super awesome and has alot to say lol so hopefully this can help her say it.

---

## What It Does

One button. Say a name. Make a call.

1. **She presses a single large physical button** on her table — no touchscreen involved
2. **Her phone wakes up** automatically, even from sleep
3. A friendly voice asks: *"Who would you like to call?"*
4. **She says the name** — naturally, however she'd say it
5. The app reads it back: *"You want to call [Name] — is that correct?"*
6. She says **"Yes"** and the call goes through. **"No"** to try again.

And if her voice isn't cooperating that day, it reads the names aloud instead and she presses the same button on the one she wants. There is no way to end up stuck.

---

## Why v1 didn't work, and what changed

The first version could hear her fine. It just threw away what it heard.

### It compared spoken names as raw text

`ContactHelper` matched with exact word equality and a prefix check. Parkinson's affects articulation, so the recognizer returns names spelled the way they sounded — "Marjorie" comes back as `margery`, "Kathleen" as `cathleen`. `"margery".startsWith("marjorie")` is false, so: no match, *"Didn't catch that."*

Names are now compared **phonetically**, using Double Metaphone, plus Jaro-Winkler and bigram similarity. `margery`, `marjory`, `margerie` and `marjery` all resolve to Marjorie Hall.

### It could dial the wrong person on purpose

"call Mom" split into `["call", "mom"]`. The rule that needed *all* words to appear in the contact name failed, so it fell through to the rule where *any* word prefix-matched — where **"call" matched a contact named "Callie" and scored exactly the same as "mom" matching "Mom"**. `maxByOrNull` returned whichever came first. That's a coin flip between the right person and a stranger, and it's the most likely source of the wrong-number calls.

Command words are now stripped before matching and can never select a contact.

### "No" could place a call

The confirmation step had `"call"` in its list of *affirmatives* and used substring matching, so answering *"no, I want to call Betty"* dialled whoever was pending. A "no" anywhere in the answer is now a rejection, full stop.

### It only looked at one guess

It walked the recognizer's alternatives and stopped at the first that matched anything — so a weak match on guess #1 beat a perfect match on guess #3. Now **every** hypothesis is scored against every contact and the global best wins, including partial results, which for an unclear speaker are often closer to the truth than the final answer.

### One interruption killed it permanently

`isActive` was cleared in `onPause()` and never restored, because there was no `onResume()`. A single notification part-way through and every callback silently returned. The dialer is now an explicit state machine where every stage is re-enterable.

### The button couldn't open the dialer on a modern phone

The service called `startActivity()` from the background, which Android 10+ blocks outright. The manifest already asked for `USE_FULL_SCREEN_INTENT` — the correct mechanism — but nothing used it. It does now, the same way an incoming call does.

### The firmware never configured the button pin

`setup()` had no `pinMode(BUTTON_PIN, INPUT_PULLUP)`, leaving GPIO 13 floating. The disconnect check was also inverted (`!connected && ...` can never fire on a dropped link), so a lost connection was never noticed.

### It asked her a question and then didn't listen to the answer

This one was invisible in the code and obvious in her hands. The dialer spoke *"Who would you like to call?"* — nearly two seconds — and only opened the microphone once it had finished. Add the button's connect-and-write dance in front of it and there were three to five seconds between her pressing the sunflower and anything being able to hear her.

So she answered while the screen lit up, which is the natural thing to do, and the phone heard none of it. Then it asked again. From where she was sitting the thing simply did not work, over and over.

The microphone now opens first, behind a short tone, and the spoken question only follows if she hasn't started talking within two seconds. Anyone who prefers to wait to be asked still gets asked; anyone who answers straight away is finally heard. The contact list loads alongside instead of blocking the start, and the speech engine is kept warm by the background service so the first prompt doesn't pay for its cold start.

---

## What's new

**It learns her voice.** Every confirmed call files what the recognizer heard against that contact. Mis-transcriptions are consistent for a given speaker, so one correction is permanent — and the most valuable case is when speech fails and she reaches someone by scanning instead, because whatever it misheard *then* is exactly the mapping worth keeping.

**Single-switch scanning.** After two unsuccessful attempts it stops asking and starts reading names aloud, most-called first, with a generous pause on each. She presses the button on the one she wants. No speech, no aiming at a touch target. The volume keys work as a backup switch.

**It uses her call history.** `TIMES_CONTACTED` stopped being maintained in Android 10, so familiarity is computed from the call log directly. It only ever breaks near-ties — it can't promote a bad match.

**Nicknames, both directions.** "Betty" finds Elizabeth; "Peggy" finds Margaret.

**A teaching screen.** Sit with her, she says a name, and you see exactly what the recognizer produced and how every contact scored — then tell it who she meant. This is the part that was missing: there was previously no way to tell whether the microphone heard nothing, the recognizer produced nonsense, or the matching logic threw away a perfect transcription. It was usually the last one.

**It never blames her.** No error codes, no dead ends. Every failure path leads somewhere.

---

## How It Works

Two parts that talk over Bluetooth Low Energy — by broadcasting, not by connecting.

### The Button (ESP32)
An Aitrip ESP32-S3 SuperMini inside a 3D-printed sunflower on a spring. Pressing it closes a contact, which physically applies power. The firmware wakes, broadcasts one advertisement saying a press happened, waits to be acknowledged, and switches itself back off — about a second and a half, start to finish. There is no main loop.

It used to be a BLE *client*: scan for the phone, connect, discover services, write a characteristic. Four round trips before anything happened, taking two to six seconds from cold, over a link Android is free to tear down whenever it wants to save power. That is why it stopped working. A press is one bit travelling one way and does not need a connection.

Because there is no link to hold open, the board can cut its own power between presses — see [`esp32_firmware/WIRING.md`](esp32_firmware/WIRING.md) for the latch circuit and the battery maths.

### The Android App
`ButtonService` runs in the foreground with a filtered BLE scan — the matching happens in the Bluetooth chip, not by waking the app for every advertisement in the building. On a press it posts a full-screen-intent notification, which the system uses to launch `DialerActivity` over the lock screen, and broadcasts a short acknowledgement so the button knows it was heard and can stop.

---

## Project Structure

```
app/src/main/java/com/sovereignvoice/granna/
├── MainActivity.kt              # Setup, permissions, service launcher
├── DialerActivity.kt            # Voice dialer — explicit state machine
├── TrainingActivity.kt          # Teaching and diagnostics screen
├── ButtonService.kt             # Filtered BLE scan + full-screen-intent launch
├── BootReceiver.kt              # Restarts the service after a reboot
│
├── match/                       # Pure Kotlin, no Android — unit tested
│   ├── DoubleMetaphone.kt       #   phonetic encoding
│   ├── StringDistance.kt        #   Levenshtein, Jaro-Winkler, Dice
│   ├── TextNormalizer.kt        #   filler stripping, yes/no classification
│   ├── Nicknames.kt             #   bidirectional nickname table
│   ├── NameMatcher.kt           #   the scoring engine
│   └── MatchModels.kt
│
├── contacts/ContactRepository.kt  # Contacts, nicknames, call-history prior
├── learn/AliasStore.kt            # Learned pronunciations
├── scan/ScanController.kt         # Single-switch scanning
└── speech/
    ├── VoiceInput.kt            # Hypothesis harvesting, silent retries
    ├── Earcon.kt                # The "speak now" tone
    └── Prompts.kt               # Audio focus, prompt sequencing

app/src/test/java/.../match/     # 40 tests covering the real failure cases
esp32_firmware/granna_button/    # ESP32-S3 firmware
esp32_firmware/WIRING.md         # Circuit, parts, battery life, flashing
```

---

## Hardware

| Part | Details |
|------|---------|
| Microcontroller | Aitrip ESP32-S3 SuperMini (4MB flash, no PSRAM) |
| Build target | `esp32:esp32:esp32s3` — **not** `XIAO_ESP32S3`, which assumes 8MB + PSRAM |
| Button pin | GPIO 13 — deep-sleep build only |
| Power hold pin | GPIO 12 — latch build only |
| LED pin | GPIO 48 — onboard **WS2812** RGB, needs `rgbLedWrite()`, not `digitalWrite()` |
| BLE role | Broadcaster. It never connects to anything. |

Full wiring, the soft-latch power circuit, the bill of materials and the
flashing instructions are in [`esp32_firmware/WIRING.md`](esp32_firmware/WIRING.md).

**The protocol.** One advertisement each way, manufacturer ID `0xFFFF` (which the
Bluetooth SIG reserves for exactly this kind of private use):

```
button → phone   FF FF 'G' 'B' 02 <session lo> <session hi> <counter>
phone → button   FF FF 'G' 'A' 02 <session lo> <session hi> <counter>
```

The session bytes are random, generated fresh on each press. The phone acts on a
session it has not seen before and echoes it straight back, which is how the
button knows to stop broadcasting and power down. Nothing is stored on either
side between presses, and there is no pairing, bonding or connection state to go
stale. **Both ends must be updated together** — the app and the firmware are a
matched pair.

---

## Building & Installing

### Android App
1. Open in Android Studio and run, or `./gradlew assembleDebug`
2. Requires JDK 17+ (Android Studio's bundled JDK works; AGP 8.5.2, Gradle 8.8)
3. Android 8.0+ (API 26)
4. Grant permissions when asked. Contacts, microphone and phone are required; call log and notifications are optional but recommended
5. On Android 14+, allow the full-screen-intent permission when prompted — without it the button can't open the dialer on a locked phone

Run the tests with `./gradlew test`.

### ESP32 Firmware
Run `flash.bat`. It finds `arduino-cli`, installs ESP32 board support if needed, detects the port, compiles and uploads.

---

## Setting it up with her

Worth doing in one sitting:

1. Install, grant permissions, confirm the button connects (LED solid)
2. Open **Practise and Teach**
3. Have her say the ten or so people she calls most, one at a time
4. Watch what it heard and how it scored. Where it's wrong, tell it who she meant — it remembers immediately
5. Try the real dialer

Anything still unreliable after that will fall through to scanning, which works regardless.

---

## Granna Global

This is just the start. The goal is to keep building — giving back as much independence as possible to people who deserve it.

*For Granna. She's super awesome.*
