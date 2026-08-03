# The sunflower button — wiring and power

For the **Aitrip ESP32-S3 SuperMini** (ESP32-S3, 4MB flash, no PSRAM, native
USB). Firmware: `granna_button/granna_button.ino`.

If you are ever unsure which board is in front of you, ask the chip:
`esptool --port COM<n> --no-stub flash_id`. A SuperMini reports 4MB. A XIAO
ESP32-S3 reports 8MB and has 8MB of PSRAM as well — they are not
interchangeable build targets.

There are two builds. **Try Build A first** — it needs no parts you don't already
have, and it very likely lasts long enough. Build B is there because you asked
for genuine zero draw, and it delivers that, but it is a Saturday afternoon of
soldering to turn months of battery life into years of it.

---

## Pin map

| Sketch name  | GPIO | Used in  |
|--------------|------|----------|
| `BUTTON_PIN` | 13   | Build A (the sunflower's existing wiring) |
| `HOLD_PIN`   | 12   | Build B  |
| `LED_PIN`    | 48   | both — onboard **WS2812** addressable RGB |

Don't move these onto GPIO 0, 3, 45 or 46 — they are strapping pins and the
board may refuse to boot. Both pins here are below GPIO 21, which is what makes
them RTC-capable and therefore able to wake the chip or hold a level in sleep.

**The onboard LED is addressable, not a plain LED.** `digitalWrite()` does
nothing sensible with it; it needs a one-wire data protocol, which the core
provides as `rgbLedWrite()`. That is why the old firmware's LED code never
showed anything. It also means the feedback can be coloured, which is worth far
more to her than counting blinks.

---

## Build A — no extra parts

Set in the sketch:

```c
#define USE_HOLD_PIN 0
```

Wiring is just the switch:

```
  sunflower contact  ──────  GPIO 13
  sunflower contact  ──────  GND
```

No resistor needed — the firmware enables the ESP32's internal pull-up, so the
pin sits high and the sunflower pulls it to ground.

Power it from 3×AAA (4.5V) into the **5V** pin, or a 1S LiPo into the same pin —
the onboard regulator is happy from about 3.4V up.

Between presses the board sits in deep sleep. An ESP32-S3 on its own is around
10µA there, but on a board like this the regulator and USB bridge dominate and
the realistic figure is more like **50-200µA**. On 3×AAA — roughly 1000mAh —
that is somewhere between **seven months and two years**.

That is very probably fine, and it is why this is the one to try first.

---

## Build B — the latch, for true zero draw

Set in the sketch (this is the shipped default):

```c
#define USE_HOLD_PIN 1
```

### How it works

The sunflower doesn't switch the ESP32 on directly — it closes a MOSFET that
does. The first thing the firmware does on boot is hold that MOSFET closed
itself, so power stays on after she lets go. When the press has been delivered,
it lets go, and the board disconnects itself from the battery completely.

Between presses there is no circuit — not a sleeping one, an open one. What is
left is MOSFET leakage, which is nanoamps, well below the battery's own
self-discharge.

**In this build the sunflower is not wired to a GPIO at all.** It only drives
the power circuit. Power arriving *is* the press. This is deliberate: the switch
node sits at full battery voltage when released, which is above what a 3.3V pin
can take, and every way of dividing it down far enough either drains current
continuously or stops the MOSFET turning fully off.

### Parts

| Ref | Part | Notes |
|-----|------|-------|
| Q1 | **AO3401A** P-channel MOSFET | Any logic-level P-ch with Vgs(th) under −2V. Sold on SOT-23 breakout boards if you'd rather not solder SMD. |
| Q2 | **2N3904** NPN transistor | TO-92. A bipolar on purpose — a 2N7000 MOSFET here has a threshold up to 3V and would be marginal on a 3.3V pin. |
| R1 | 100kΩ | Gate pull-up. This is what holds the board off. |
| R2 | 10kΩ | Gate series. |
| R3 | 10kΩ | Base resistor. |
| R4 | 100kΩ | Base pull-down — keeps Q2 off during the ~200ms before the firmware takes control. Do not omit it. |
| C1 | 10µF, 10V or better | Holds the latch closed long enough to boot. |

### Connections

Two named junctions: **G** (Q1's gate) and **A** (the switch node).

```
  Q1 source ............. BATT+
  Q1 drain .............. board 5V pin
  Q1 gate ............... G

  R1 .................... G  to  BATT+
  R2 .................... G  to  A

  sunflower switch ...... A  to  GND
  C1 (+ to A) ........... A  to  GND

  Q2 collector .......... A
  Q2 emitter ............ GND
  Q2 base ............... B
  R3 .................... B  to  GPIO 12
  R4 .................... B  to  GND

  BATT− ................. GND, and GND to a board GND pin
```

### What each state does

| | Q1 gate | Q1 | Result |
|---|---|---|---|
| Resting | at BATT+ via R1 | off | No connection. Nothing flows anywhere. |
| Pressed | pulled to ~0.4V via R2 | on | Board powers up. |
| Booted, ~200ms in | held down by Q2 | on | Stays on after she lets go. |
| Press delivered | released, C1 recharges | off after ~1.5s | Back to nothing. |

### Two details worth not changing

**R4 exists because GPIO 12 floats during boot.** For the first fraction of a
second after power arrives, before the firmware runs, that pin is an input and
its level is undefined. R4 pins Q2's base to ground so a floating pin can't
switch the latch at random.

**C1 covers the gap between the press and the firmware.** A quick tap might only
close the switch for 150ms, and the board takes about 200ms to boot and grab the
hold pin. C1 keeps the gate down for roughly 1.5 seconds after release, so even
the briefest brush of the sunflower results in a full press. Larger is safer but
slower to switch off; anything from 10µF to 47µF works.

The firmware knows about that decay: after dropping the hold pin it sleeps with
a 2.5 second timer set (`POWER_DECAY_US`). Normally power dies first and the
timer never fires. But if she presses again while the rail is still collapsing,
the board is still alive — and the timer reboots it into a fresh press instead
of leaving it asleep with no way to wake. If you change C1, change that constant
to match.

### Battery

Feed the latch from 3×AAA (4.5V) or a 1S LiPo into the **5V** pin.

**Do not use a coin cell.** A CR2032 has on the order of 200Ω of internal
resistance, and the ESP32-S3 pulls 100-300mA in bursts while the radio is
transmitting. The cell's voltage collapses under that and the board browns out
and reboots — intermittently, which is the worst way for it to fail. If you need
something small enough to sit inside the sunflower, use a small LiPo pouch
instead: a 401230 is about 12×30×4mm, holds 100-150mAh, and delivers the current
without complaint. On the figures below that is still well over a year of use.

If you fit a LiPo, put any charging circuit on the battery side of Q1 rather than
the load side, or charging will only work while the latch happens to be closed.

Energy per press is roughly 0.03mAh — about a second and a half of radio and
CPU. Twenty presses a day is 0.6mAh a day, so a 500mAh cell holds **over two
years of pressing**. In practice the cell's own self-discharge, a few percent a
month, will decide when it needs charging, not her use of it.

---

## What the light means

| Light | Meaning |
|---|---|
| White, steady | Awake, calling the phone |
| **Green**, twice | The phone has it. She can talk. |
| **Red**, three times slowly | It didn't get through — out of range, phone off, or the app has been stopped |
| Nothing at all | Flat battery, or the switch isn't making contact |

The onboard LED is invisible once the printed sunflower is closed up. If you
want her to actually see this — the red case especially, which is the difference
between "she said it wrong" and "the phone is in the other room" — bring it out.

Two options: run the WS2812's data line to an external addressable LED and keep
the colours, or fit an ordinary LED (with a ~330Ω resistor to GND) on a free pin,
point `LED_PIN` at it and set `LED_IS_RGB 0`. The second loses green-versus-red
and falls back to counting flashes.

---

## Flashing

Plug the board in over USB-C and:

```
arduino-cli compile --fqbn esp32:esp32:esp32s3 esp32_firmware/granna_button
arduino-cli upload  --fqbn esp32:esp32:esp32s3 -p COM<n> esp32_firmware/granna_button
```

Or open `granna_button.ino` in the Arduino IDE, select **ESP32S3 Dev Module**,
and upload. That board's defaults — 4MB flash, PSRAM disabled — are already
correct for this one.

**Do not build it as XIAO_ESP32S3.** That variant assumes 8MB of flash and 8MB
of PSRAM, neither of which this board has, so the partition table is wrong.

Needs the **esp32 board package 3.x** (3.3.8 is what this was written and
compiled against). It will not build on 2.x — the BLE library changed its
payload types between the two.

If the board doesn't appear as a serial port, hold **BOOT** while plugging it in.

### Debugging

Set `#define DEBUG_SERIAL 1`, build with `CDCOnBoot=cdc` so the native USB shows
up as a serial port, and open the monitor at 115200:

```
arduino-cli compile --fqbn esp32:esp32:esp32s3:CDCOnBoot=cdc esp32_firmware/granna_button
```

That adds about 1.5 seconds to every press, so turn it back off afterwards — it
is the single biggest avoidable delay in the whole path.

If the acknowledgement ever misbehaves, `#define WAIT_FOR_ACK 0` makes the button
broadcast blindly for a fixed 2.5 seconds and shut down without waiting to be
told it worked. Less feedback, fewer moving parts.

---

## The app has to match

The phone and the button now speak a small fixed protocol, and **both ends must
be updated together**. Flashing this firmware without installing the matching
app release, or the reverse, gives you a button that does nothing.

One BLE advertisement each way, manufacturer ID `0xFFFF`:

```
  button → phone   FF FF 'G' 'B' 02 <session lo> <session hi> <counter>
  phone → button   FF FF 'G' 'A' 02 <session lo> <session hi> <counter>
```

The session bytes are random per press. The phone acts on a session it hasn't
seen before and echoes it straight back, which is how the button knows to stop
shouting and switch off. Nothing is stored on either side between presses.
