# The sunflower button — wiring and power

For the Seeed **XIAO ESP32-S3**. Firmware: `granna_button/granna_button.ino`.

There are two builds. **Try Build A first** — it needs no parts you don't already
have, and it very likely lasts long enough. Build B is there because you asked
for genuine zero draw, and it delivers that, but it is a Saturday afternoon of
soldering to turn months of battery life into years of it.

---

## Pin map (XIAO ESP32-S3)

| Sketch name  | Pad | GPIO | Used in  |
|--------------|-----|------|----------|
| `BUTTON_PIN` | D1  | 2    | Build A  |
| `HOLD_PIN`   | D3  | 4    | Build B  |
| `LED_PIN`    | —   | 21   | both (onboard orange LED, lights when driven **low**) |

Don't move these onto GPIO 3, 45 or 46 — they are strapping pins and the board
may refuse to boot. GPIO 13, which the old firmware used for the button, is not
brought out on the XIAO at all; that pin number came from the older Aitrip
devkit and would never have worked on this board.

---

## Build A — no extra parts

Set in the sketch:

```c
#define USE_HOLD_PIN 0
```

Wiring is just the switch:

```
  sunflower contact  ──────  D1 (GPIO 2)
  sunflower contact  ──────  GND
```

No resistor needed — the firmware enables the ESP32's internal pull-up, so the
pin sits high and the sunflower pulls it to ground.

Battery: a 1S LiPo on the **BAT+ / BAT−** pads underneath. Charging over USB-C
keeps working normally.

Between presses the board sits in deep sleep. Seeed quote about **14µA** for a
bare XIAO ESP32-S3; in practice people measure anywhere from that up to around
100µA depending on the board revision and what else is attached. On a 500mAh
cell that is somewhere between **seven months and four years** on a charge.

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
  Q1 drain .............. XIAO 5V pin
  Q1 gate ............... G

  R1 .................... G  to  BATT+
  R2 .................... G  to  A

  sunflower switch ...... A  to  GND
  C1 (+ to A) ........... A  to  GND

  Q2 collector .......... A
  Q2 emitter ............ GND
  Q2 base ............... B
  R3 .................... B  to  XIAO D3 (GPIO 4)
  R4 .................... B  to  GND

  BATT− ................. GND, and GND to a XIAO GND pad
```

### What each state does

| | Q1 gate | Q1 | Result |
|---|---|---|---|
| Resting | at BATT+ via R1 | off | No connection. Nothing flows anywhere. |
| Pressed | pulled to ~0.4V via R2 | on | Board powers up. |
| Booted, ~200ms in | held down by Q2 | on | Stays on after she lets go. |
| Press delivered | released, C1 recharges | off after ~1.5s | Back to nothing. |

### Two details worth not changing

**R4 exists because GPIO 4 floats during boot.** For the first fraction of a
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

Feed the latch from a 1S LiPo into the **5V pin** (the XIAO's regulator is happy
from about 3.4V up), or from 3×AAA.

Note that with the latch in the battery line, **USB charging through the BAT
pads will not work** unless the latch happens to be closed. If you want charging
to keep working, wire the charger to the battery ahead of Q1 rather than behind
it.

Energy per press is roughly 0.03mAh — about a second and a half of radio and
CPU. Twenty presses a day is 0.6mAh a day, so a 500mAh cell holds **over two
years of pressing**. In practice the cell's own self-discharge, a few percent a
month, will decide when it needs charging, not her use of it.

---

## What the light means

| Light | Meaning |
|---|---|
| On, steady | Awake, calling the phone |
| Two quick blinks | The phone has it. She can talk. |
| Three slow blinks | It didn't get through — out of range, phone off, or the app has been stopped |
| Nothing at all | Flat battery, or the switch isn't making contact |

The onboard LED is likely invisible inside the 3D-printed sunflower. If you want
her to actually see this, run an external LED (with a ~330Ω resistor to GND) off
a spare pad and point `LED_PIN` at it — D5 (GPIO 6) is free in both builds. The
three-slow-blinks case is the one worth being able to see: it is the difference
between "she pressed it wrong" and "the phone is in the other room".

---

## Flashing

Plug the XIAO in over USB-C and:

```
arduino-cli compile --fqbn esp32:esp32:XIAO_ESP32S3 esp32_firmware/granna_button
arduino-cli upload  --fqbn esp32:esp32:XIAO_ESP32S3 -p COM<n> esp32_firmware/granna_button
```

Or open `granna_button.ino` in the Arduino IDE, select **XIAO_ESP32S3**, and
upload. Needs the **esp32 board package 3.x** (3.3.8 is what this was written and
compiled against). It will not build on 2.x — the BLE library changed its payload
types between the two.

If the board doesn't appear as a serial port, hold **BOOT** while plugging it in.

### Debugging

Set `#define DEBUG_SERIAL 1` and open the serial monitor at 115200. That adds
about 1.5 seconds to every press, so turn it back off afterwards — it is the
single biggest avoidable delay in the whole path.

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
