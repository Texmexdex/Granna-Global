/**
 * Granna Button — Aitrip ESP32-S3 SuperMini
 * =========================================
 *
 * The sunflower on her table. Press it, her phone opens the voice dialer.
 *
 * This version does one thing: wake up, shout, check it was heard, and switch
 * itself off. There is no connection, no pairing, no bonding, no GATT, no
 * reconnect logic and no main loop. Everything happens once, in setup(), in a
 * straight line, and then the board dies until she presses it again.
 *
 * ── Why it was rewritten ───────────────────────────────────────────────────
 *
 * The old firmware was a BLE *client*. On every press it had to scan for the
 * phone, connect, discover services, find a characteristic and write to it.
 * That is four round trips before anything happens, and any one of them can
 * fail or stall. From a cold start it took somewhere between two and six
 * seconds, and it left a connection open that Android is free to tear down
 * whenever it decides to save power — which is why it stopped connecting.
 *
 * A press does not need a connection. It needs to move one number, one way.
 * So this broadcasts an ordinary BLE advertisement — the same mechanism a shop
 * beacon uses — and the phone picks it out of the air. Nothing to negotiate,
 * nothing to keep alive, nothing to go stale between presses.
 *
 * That is also what makes the battery work possible: with no link to maintain,
 * the board only has to be alive for about a second per press, so it can cut
 * its own power for the rest of the time. See WIRING.md for the circuit.
 *
 * ── What happens when she presses it ───────────────────────────────────────
 *
 *   t≈0ms     the button closes and physically applies power
 *   t≈180ms   setup() runs; the hold pin goes high so power stays on when she
 *             lets go; the light comes on so she can see it woke up
 *   t≈600ms   advertising starts, repeating every 20ms
 *   t≈750ms   the phone hears it and opens the dialer
 *   t≈850ms   the phone broadcasts an acknowledgement
 *   t≈900ms   we see the acknowledgement, flash green, and cut our own power
 *
 * If no acknowledgement arrives it keeps shouting for ACK_TIMEOUT_MS, flashes
 * red three times so she can see it did not get through, and shuts down anyway.
 * She is never left looking at a dead sunflower wondering.
 *
 * ── Build settings ─────────────────────────────────────────────────────────
 *
 *   Board:  "ESP32S3 Dev Module"  (esp32:esp32:esp32s3)
 *   Flash:  4MB, PSRAM disabled   — both are the defaults for that board
 *   Core:   ESP32 Arduino core 3.x
 *
 *   arduino-cli compile --fqbn esp32:esp32:esp32s3 esp32_firmware/granna_button
 *
 * Do NOT build this as XIAO_ESP32S3. That variant assumes 8MB of flash and
 * 8MB of PSRAM; this board has 4MB and none, and the partition table would be
 * wrong. The chip reports it: `esptool flash_id` says 4MB here.
 *
 * Written against core 3.3.8, which builds NimBLE on the S3 rather than
 * Bluedroid. Core 2.x will not compile this — the advertising and scan payload
 * types changed from std::string to Arduino String, which is why the raw byte
 * helpers below exist rather than the convenience setters.
 */

#include <BLEDevice.h>
#include <BLEAdvertising.h>
#include <BLEScan.h>
#include <BLEAdvertisedDevice.h>
#include <esp_random.h>
#include <esp_sleep.h>
#include <driver/rtc_io.h>

// ── Hardware ────────────────────────────────────────────────────────────────
//
// Aitrip ESP32-S3 SuperMini: 4MB flash, no PSRAM, native USB.
//
// Pins must be RTC-capable (GPIO 0-21 on the S3) to wake the chip or hold their
// state while it sleeps. GPIO 0, 3, 45 and 46 are strapping pins — don't.

#define BUTTON_PIN      GPIO_NUM_13  // Where the sunflower is already wired.
#define HOLD_PIN        GPIO_NUM_12  // Holds the power latch closed (latch build).

// The SuperMini's onboard LED is a single addressable WS2812, not a plain one,
// so digitalWrite() does nothing useful with it — it needs a data protocol. The
// core provides rgbLedWrite() for exactly this, no library needed.
//
// It being colour is a real gain rather than a nuisance: green and red mean
// something to her across a room in a way that counting blinks never will.
//
// Set LED_IS_RGB to 0 and point LED_PIN at an ordinary LED if you fit an
// external one inside the sunflower, which you will want to — the onboard one
// is invisible once the print is closed up.
#define LED_PIN         48
#define LED_IS_RGB      1
#define LED_ACTIVE_LOW  0   // plain LEDs only; ignored when LED_IS_RGB is 1

// WS2812s are painfully bright at full scale. This is enough to read at arm's
// length without being unpleasant to sit next to.
#define LED_BRIGHTNESS  40

// Which of the two builds in WIRING.md you have made.
//
//   0 — no extra parts, and the default. The switch connects BUTTON_PIN to
//       ground and wakes the board out of deep sleep. Draw between presses:
//       tens of microamps. This is what works on a bare board with the
//       sunflower wired straight to GPIO 13, which is how it is wired today.
//
//   1 — latch fitted. The switch drives the power circuit and nothing else; it
//       is not wired to a GPIO at all, because the switch node sits at battery
//       voltage when released and that is above what the pin can take. Power
//       arriving *is* the press. Draw between presses: nothing measurable.
//
// The default is 0 deliberately. With 1 the button pin is never even
// configured, so flashing it onto a board with no latch gives you a sunflower
// that does nothing at all — and nothing to suggest why.
#define USE_HOLD_PIN    0

// Serial costs a second and a half of start-up, which is the single biggest
// avoidable delay in the whole path. Off in normal use.
#define DEBUG_SERIAL    0

// Whether to wait for the phone to confirm it heard the press.
//
//   0 — and the default. Broadcast for BLIND_BROADCAST_MS, then sleep. The
//       radio only ever transmits, so there is nothing that can stall.
//
//   1 — also listen for the phone's acknowledgement, which lets the board stop
//       early and lets the light say whether the phone actually got it.
//
// Set to 0 because the first board it ran on never reached deep sleep: the
// light stayed white and the only way to get another press out of it was the
// reset button. Advertising and scanning at the same time is the only thing in
// here that can block, which makes it the suspect. The scan is non-blocking
// now, but off by default until there is a board it has been seen to work on —
// a button that always works and says less beats one that says more and hangs.
#define WAIT_FOR_ACK        0
#define BLIND_BROADCAST_MS  2000

// ── Protocol — must match ButtonService.kt ──────────────────────────────────
//
// Company ID 0xFFFF is what the Bluetooth SIG reserves for testing and internal
// use, which is exactly what this is.

#define COMPANY_ID_LO   0xFF
#define COMPANY_ID_HI   0xFF
#define PROTOCOL_VER    0x02

#define TAG_PRESS_0     'G'
#define TAG_PRESS_1     'B'   // Granna Button — us
#define TAG_ACK_0       'G'
#define TAG_ACK_1       'A'   // Granna Ack — the phone

// ── Timing ──────────────────────────────────────────────────────────────────

#define ACK_TIMEOUT_MS    6000   // how long to keep shouting before giving up
#define SCAN_SLICE_S      1      // each blocking scan call runs this long
#define RELEASE_WAIT_MS   8000   // don't sleep while she is still holding it

// Latch build only: how long to allow for power to actually die after the hold
// pin drops. With the recommended 10µF latch capacitor the rail collapses in
// about 1.5s, so this is comfortably past it. See WIRING.md.
#define POWER_DECAY_US    2500000ULL

// ── State ───────────────────────────────────────────────────────────────────

static volatile bool gotAck = false;

// Identifies this press. Power is cut between presses, so there is nothing to
// remember and nothing to store: a fresh random number each boot is all the
// phone needs to tell one press from the next, and it costs no flash writes.
static uint8_t sessionLo = 0;
static uint8_t sessionHi = 0;
static uint8_t pressCounter = 1;

// ── Light ───────────────────────────────────────────────────────────────────
//
// The only feedback she gets. It has to mean something at a glance, from across
// a room, without her glasses.

/** Colours, scaled to LED_BRIGHTNESS. Ignored on a plain single-colour LED. */
enum Colour : uint8_t { OFF, WAKING, GOOD, BAD };

static void led(Colour c) {
#if LED_IS_RGB
  const uint8_t b = LED_BRIGHTNESS;
  switch (c) {
    case OFF:    rgbLedWrite(LED_PIN, 0, 0, 0); break;
    case WAKING: rgbLedWrite(LED_PIN, b, b, b); break;  // white: awake, working
    case GOOD:   rgbLedWrite(LED_PIN, 0, b, 0); break;  // green: the phone has it
    case BAD:    rgbLedWrite(LED_PIN, b, 0, 0); break;  // red: it didn't get through
  }
#else
  const bool on = (c != OFF);
#if LED_ACTIVE_LOW
  digitalWrite(LED_PIN, on ? LOW : HIGH);
#else
  digitalWrite(LED_PIN, on ? HIGH : LOW);
#endif
#endif
}

static void blink(Colour c, int times, int onMs, int offMs) {
  for (int i = 0; i < times; i++) {
    led(c);
    delay(onMs);
    led(OFF);
    delay(offMs);
  }
}

// ── Logging ─────────────────────────────────────────────────────────────────

#if DEBUG_SERIAL
#define LOG(x)    Serial.println(x)
#define LOGF(...) Serial.printf(__VA_ARGS__)
#else
#define LOG(x)
#define LOGF(...)
#endif

// ── Advertising payload ─────────────────────────────────────────────────────
//
// Built as raw bytes rather than through setManufacturerData(), which takes an
// Arduino String and would truncate at the first zero byte — and one of the
// session bytes is random, so it is zero one time in 256. That would have been
// a button that mysteriously failed to be acknowledged now and then, which is
// the worst kind of bug to have in her hands.

static void buildPressPayload(uint8_t *out) {
  out[0] = 0x09;             // length of this AD structure: type + 8 bytes
  out[1] = 0xFF;             // AD type: manufacturer specific data
  out[2] = COMPANY_ID_LO;
  out[3] = COMPANY_ID_HI;
  out[4] = TAG_PRESS_0;
  out[5] = TAG_PRESS_1;
  out[6] = PROTOCOL_VER;
  out[7] = sessionLo;
  out[8] = sessionHi;
  out[9] = pressCounter;
}

/** Finds the manufacturer-specific field inside a raw advertisement. */
static const uint8_t *findManufacturerData(const uint8_t *payload, size_t len, size_t *outLen) {
  size_t i = 0;
  while (i + 1 < len) {
    uint8_t fieldLen = payload[i];
    if (fieldLen == 0 || i + 1 + fieldLen > len) break;
    if (payload[i + 1] == 0xFF) {
      *outLen = fieldLen - 1;
      return &payload[i + 2];
    }
    i += 1 + fieldLen;
  }
  return nullptr;
}

// ── Listening for the phone's acknowledgement ───────────────────────────────

#if WAIT_FOR_ACK

class AckListener : public BLEAdvertisedDeviceCallbacks {
  void onResult(BLEAdvertisedDevice device) override {
    if (gotAck) return;

    size_t mfgLen = 0;
    const uint8_t *mfg = findManufacturerData(device.getPayload(), device.getPayloadLength(), &mfgLen);
    if (mfg == nullptr || mfgLen < 8) return;

    if (mfg[0] != COMPANY_ID_LO || mfg[1] != COMPANY_ID_HI) return;
    if (mfg[2] != TAG_ACK_0 || mfg[3] != TAG_ACK_1) return;
    if (mfg[4] != PROTOCOL_VER) return;

    // Must acknowledge *this* press, not one it sent a moment ago for the
    // previous one. Compared byte for byte against what we broadcast, so there
    // is no endianness to get wrong at either end.
    if (mfg[5] != sessionLo || mfg[6] != sessionHi || mfg[7] != pressCounter) return;

    LOG("Phone acknowledged.");
    gotAck = true;
  }
};

static AckListener ackListener;

/** Required by the non-blocking form of BLEScan::start(). Nothing to do. */
static void scanFinished(BLEScanResults results) {}

#endif  // WAIT_FOR_ACK

// ── Broadcasting the press ──────────────────────────────────────────────────

static void startBroadcasting() {
  BLEDevice::init("");  // no name: it costs advertising bytes and start-up time

  uint8_t adStructure[10];
  buildPressPayload(adStructure);

  BLEAdvertisementData advData;
  advData.setFlags(0x04);  // BR/EDR not supported
  advData.addData((char *)adStructure, sizeof(adStructure));

  BLEAdvertising *adv = BLEDevice::getAdvertising();
  adv->setAdvertisementData(advData);
  adv->setScanResponse(false);

  // Nobody is meant to connect to us, and saying so lets the phone's radio
  // deal with the packet more cheaply.
  //
  // The two stacks number this differently and the wrapper passes the value
  // straight through: under NimBLE it lands in conn_mode (non-connectable is
  // 0), under Bluedroid in adv_type (non-connectable is 3). Core 3.x builds
  // NimBLE for the S3; the Bluedroid arm is here so the sketch still means the
  // same thing if that ever changes.
#if defined(CONFIG_NIMBLE_ENABLED)
  adv->setAdvertisementType(BLE_GAP_CONN_MODE_NON);
#else
  adv->setAdvertisementType(ADV_TYPE_NONCONN_IND);
#endif

  // 20-30ms between repeats. Fast, because this only runs for about a second:
  // the sooner a packet lands inside one of the phone's listening windows, the
  // sooner her screen lights up.
  adv->setMinInterval(0x20);  // 32 × 0.625ms = 20ms
  adv->setMaxInterval(0x30);  // 48 × 0.625ms = 30ms

  adv->start();
  LOGF("Broadcasting press: session=%02X%02X counter=%u\n", sessionHi, sessionLo, pressCounter);
}

static void stopBroadcasting() {
  BLEDevice::getAdvertising()->stop();
}

// ── Shutting down ───────────────────────────────────────────────────────────

/**
 * Ends the press and gives up power.
 *
 * With the latch circuit fitted, dropping HOLD_PIN opens the MOSFET and the
 * board genuinely loses power a moment later — no draw at all between presses,
 * which is the point. Deep sleep is entered regardless: it keeps the chip quiet
 * during the short decay while the gate capacitor discharges, and it means this
 * same sketch still works on a board with no latch fitted.
 */
static void shutDown() {
  stopBroadcasting();
  led(OFF);

#if USE_HOLD_PIN
  // Let go of the latch. The gate resistor pulls the MOSFET off and keeps it
  // off, so what is left between presses is leakage measured in nanoamps.
  digitalWrite(HOLD_PIN, LOW);

  // Power does not vanish instantly: the latch capacitor takes about a second
  // and a half to charge back up through the gate resistors. Sleep through it
  // — but set a timer for slightly longer than the decay takes.
  //
  // If power really did go away, the timer never fires and none of this
  // matters. If it did *not* — because she pressed again during the decay, or
  // never let go — then we are still powered, and without this we would be
  // asleep with no way to wake: a dead sunflower until she waited it out. Her
  // tremor makes a double press likely, so that had to be impossible. Waking
  // here reboots straight back into setup(), which is exactly a fresh press.
  esp_sleep_enable_timer_wakeup(POWER_DECAY_US);
#else
  // No latch fitted. The button is wired to BUTTON_PIN and wakes us instead.
  //
  // Never sleep while it is still held down: ext0 wakes on a LOW pin, so we
  // would wake straight back up, over and over, and flatten the battery.
  uint32_t waitStart = millis();
  while (digitalRead(BUTTON_PIN) == LOW && (millis() - waitStart) < RELEASE_WAIT_MS) {
    delay(20);
  }

  // The pull-up has to be set up through the RTC peripheral, not the ordinary
  // GPIO one.
  //
  // pinMode(INPUT_PULLUP) configures the *digital* pull-up, and the digital
  // GPIO block is powered down in deep sleep. Calling rtc_gpio_pullup_en() on
  // its own is not enough either: until rtc_gpio_init() hands the pad over to
  // the RTC block, that call writes a register that is not driving anything.
  //
  // Either way the result is the same and it is the worst possible one — the
  // pin floats while asleep. A long open wire on a floating input is an
  // aerial: it drifts to whatever the room induces on it, so the board either
  // never wakes, or wakes over and over on nothing. That is exactly the mix of
  // "the button does nothing" and "it never goes to sleep" this was doing.
  rtc_gpio_init(BUTTON_PIN);
  rtc_gpio_set_direction(BUTTON_PIN, RTC_GPIO_MODE_INPUT_ONLY);
  rtc_gpio_pulldown_dis(BUTTON_PIN);
  rtc_gpio_pullup_en(BUTTON_PIN);

  esp_sleep_enable_ext0_wakeup(BUTTON_PIN, 0);
#endif

  LOG("Sleeping.");
#if DEBUG_SERIAL
  Serial.flush();
#endif
  esp_deep_sleep_start();
}

// ── The whole program ───────────────────────────────────────────────────────

void setup() {
  // First instruction in the sketch, before anything slow. Until this line
  // runs, the only things keeping the board alive are her finger on the button
  // and the charge in the latch capacitor.
#if USE_HOLD_PIN
  pinMode(HOLD_PIN, OUTPUT);
  digitalWrite(HOLD_PIN, HIGH);
#endif

#if !LED_IS_RGB
  pinMode(LED_PIN, OUTPUT);
#endif
  led(WAKING);  // "I'm awake" — lit within about 200ms of her pressing it

#if !USE_HOLD_PIN
  pinMode(BUTTON_PIN, INPUT_PULLUP);
#endif

#if DEBUG_SERIAL
  Serial.begin(115200);
  delay(1500);
  Serial.println();
  Serial.println("=== Granna Button ===");

  // Says whether the sunflower woke us or something else did. Without this
  // there is no way to tell a button that works from a reset button being
  // pressed, or from a board waking itself on a floating pin.
  switch (esp_sleep_get_wakeup_cause()) {
    case ESP_SLEEP_WAKEUP_EXT0:
      Serial.println("Woken by the button. This is what should happen.");
      break;
    case ESP_SLEEP_WAKEUP_TIMER:
      Serial.println("Woken by the timer (latch build: power did not drop).");
      break;
    case ESP_SLEEP_WAKEUP_UNDEFINED:
      Serial.println("Fresh power-on or reset, not a wake.");
      break;
    default:
      Serial.printf("Woken by cause %d.\n", (int)esp_sleep_get_wakeup_cause());
      break;
  }
  Serial.printf("Button pin reads %s right now.\n",
                digitalRead(BUTTON_PIN) ? "HIGH (released)" : "LOW (pressed)");
#endif

  uint32_t r = esp_random();
  sessionLo = (uint8_t)(r & 0xFF);
  sessionHi = (uint8_t)((r >> 8) & 0xFF);
  pressCounter = 1;

  startBroadcasting();

#if WAIT_FOR_ACK
  BLEScan *scan = BLEDevice::getScan();
  // Duplicates on purpose: the phone also advertises a service for the old
  // fallback path, and with duplicates filtered we would be told about that
  // advertisement once and then never hear the acknowledgement from the same
  // address.
  // Third argument off: we read the raw bytes ourselves, so there is no reason
  // to pay for the library's field parser on every packet in the room.
  scan->setAdvertisedDeviceCallbacks(&ackListener, true, false);
  scan->setActiveScan(false);  // passive: the ack fits in the advertisement
  scan->setInterval(60);       // milliseconds
  scan->setWindow(50);         // leave the radio room to keep advertising

  // Non-blocking. The blocking form of start() waits on a semaphore that is
  // only released when the scan ends, and if scanning cannot start — which is
  // a real possibility while the same radio is advertising — it never returns
  // and the board never reaches deep sleep. Handing it a completion callback
  // makes it return straight away and lets us own the timeout ourselves.
  scan->start(ACK_TIMEOUT_MS / 1000, scanFinished, false);

  uint32_t deadline = millis() + ACK_TIMEOUT_MS;
  while (!gotAck && millis() < deadline) {
    delay(20);
  }

  scan->stop();
  stopBroadcasting();  // delivered; stop spending power on it

  if (gotAck) {
    blink(GOOD, 2, 90, 90);  // green, twice: the phone has it, she can talk
  } else {
    LOG("No acknowledgement.");
    blink(BAD, 3, 400, 250);  // red, slowly: out of range, or the phone is off
  }
#else
  // Green here means "sent", not "confirmed" — with the acknowledgement off
  // there is no way to know whether the phone was listening. Still worth
  // showing: it tells her the sunflower woke up and did its job.
  delay(BLIND_BROADCAST_MS);
  blink(GOOD, 2, 90, 90);
#endif

  shutDown();
}

void loop() {
  // Never reached: setup() ends in deep sleep.
}
