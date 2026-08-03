/**
 * Pin finder — a throwaway sketch for identifying an unfamiliar ESP32-S3 board
 * ===========================================================================
 *
 * Boards sold as "ESP32-S3 SuperMini", "S3 Zero", "S3 Mini" and so on are not
 * one design. They differ in which pin the onboard LED is on, whether that LED
 * is an ordinary one or an addressable WS2812, and which pins are brought out
 * at all. Guessing wrong produces a button that silently does nothing, which is
 * exactly the failure that is hardest to diagnose later.
 *
 * So don't guess. Flash this, watch, and press the button.
 *
 *   Part 1  Tries the onboard LED as a WS2812 — red, green, blue.
 *   Part 2  Tries the same candidate pins as ordinary LEDs.
 *   Part 3  Watches every safe pin and reports which one the switch pulls low.
 *
 * Build:
 *   arduino-cli compile --fqbn esp32:esp32:esp32s3:CDCOnBoot=cdc esp32_firmware/pin_finder
 *   arduino-cli upload  --fqbn esp32:esp32:esp32s3:CDCOnBoot=cdc -p COM<n> esp32_firmware/pin_finder
 *
 * Then open the serial monitor at 115200. Part 3 runs forever, so leave it
 * running and press the sunflower a few times.
 *
 * Flash granna_button.ino over the top when you're done — nothing here is
 * needed at runtime.
 */

#include <Arduino.h>

// Pins that are plausibly an onboard LED on this family of boards.
static const uint8_t LED_CANDIDATES[] = { 48, 47, 21, 46, 45, 43, 44, 15, 16, 17, 18 };

// Everything safe to configure as an input on an ESP32-S3.
//
// Deliberately absent: 19 and 20 are the native USB data lines and touching
// them drops the serial connection you are reading this over; 26 to 37 are
// wired to the SPI flash and PSRAM, and driving them crashes the chip.
static const uint8_t INPUT_CANDIDATES[] = {
  0,  1,  2,  3,  4,  5,  6,  7,  8,  9,  10, 11,
  12, 13, 14, 15, 16, 17, 18, 21, 38, 39, 40, 41,
  42, 43, 44, 45, 46, 47, 48
};

static const size_t LED_COUNT = sizeof(LED_CANDIDATES) / sizeof(LED_CANDIDATES[0]);
static const size_t INPUT_COUNT = sizeof(INPUT_CANDIDATES) / sizeof(INPUT_CANDIDATES[0]);

static bool lastState[INPUT_COUNT];

void setup() {
  Serial.begin(115200);

  // Native USB takes a moment to enumerate, and anything printed before the
  // host attaches is lost. Wait, but not forever — the board still has to work
  // when it is running on a battery with nothing plugged in.
  uint32_t start = millis();
  while (!Serial && (millis() - start) < 4000) {
    delay(50);
  }

  Serial.println();
  Serial.println("=== Granna pin finder ===");
  Serial.printf("Chip: %s, %d MHz, flash %u MB\n",
                ESP.getChipModel(), getCpuFrequencyMhz(),
                (unsigned)(ESP.getFlashChipSize() / (1024 * 1024)));
  Serial.println();

  // ── Part 1: is the onboard LED addressable? ──────────────────────────────
  Serial.println("--- Part 1: WS2812 (addressable RGB) test ---");
  Serial.println("Watch the board. If you see RED then GREEN then BLUE on any");
  Serial.println("of these, that pin is a WS2812 and that is the LED pin.");
  Serial.println();

  for (size_t i = 0; i < LED_COUNT; i++) {
    uint8_t pin = LED_CANDIDATES[i];
    Serial.printf("  GPIO %-2u as WS2812 ... ", pin);
    Serial.flush();
    rgbLedWrite(pin, 40, 0, 0);
    delay(500);
    rgbLedWrite(pin, 0, 40, 0);
    delay(500);
    rgbLedWrite(pin, 0, 0, 40);
    delay(500);
    rgbLedWrite(pin, 0, 0, 0);
    delay(300);
    Serial.println("done");
  }

  // ── Part 2: or is it an ordinary LED? ────────────────────────────────────
  Serial.println();
  Serial.println("--- Part 2: plain LED test ---");
  Serial.println("Each pin is driven high three times, then low three times.");
  Serial.println("Whichever makes the LED flash tells you the pin AND whether");
  Serial.println("it lights when driven high or low.");
  Serial.println();

  for (size_t i = 0; i < LED_COUNT; i++) {
    uint8_t pin = LED_CANDIDATES[i];
    pinMode(pin, OUTPUT);

    Serial.printf("  GPIO %-2u driven HIGH ... ", pin);
    Serial.flush();
    for (int n = 0; n < 3; n++) {
      digitalWrite(pin, HIGH);
      delay(250);
      digitalWrite(pin, LOW);
      delay(250);
    }
    Serial.print("then LOW ... ");
    Serial.flush();
    for (int n = 0; n < 3; n++) {
      digitalWrite(pin, LOW);
      delay(250);
      digitalWrite(pin, HIGH);
      delay(250);
    }
    pinMode(pin, INPUT);
    Serial.println("done");
  }

  // ── Part 3: where is the switch? ─────────────────────────────────────────
  Serial.println();
  Serial.println("--- Part 3: button finder ---");
  Serial.println("Every safe pin now has a pull-up on it. Press and hold the");
  Serial.println("sunflower: whichever pin goes LOW is the one it is wired to.");
  Serial.println();
  Serial.println("GPIO 0 is the onboard BOOT button, so ignore that one unless");
  Serial.println("you are actually pressing BOOT.");
  Serial.println();

  for (size_t i = 0; i < INPUT_COUNT; i++) {
    pinMode(INPUT_CANDIDATES[i], INPUT_PULLUP);
  }
  delay(50);
  for (size_t i = 0; i < INPUT_COUNT; i++) {
    lastState[i] = digitalRead(INPUT_CANDIDATES[i]);
  }

  Serial.println("Watching. Press the sunflower now.");

  // Anything already low with nothing pressed is tied low on the board and can
  // never be the switch. Worth saying so rather than letting it look like a hit.
  for (size_t i = 0; i < INPUT_COUNT; i++) {
    if (!lastState[i]) {
      Serial.printf("  (GPIO %u is already LOW at rest — tied low on the board)\n",
                    INPUT_CANDIDATES[i]);
    }
  }
}

void loop() {
  for (size_t i = 0; i < INPUT_COUNT; i++) {
    bool now = digitalRead(INPUT_CANDIDATES[i]);
    if (now != lastState[i]) {
      lastState[i] = now;
      Serial.printf(">>> GPIO %-2u went %s\n", INPUT_CANDIDATES[i], now ? "HIGH (released)" : "LOW  (PRESSED)");
    }
  }
  delay(20);
}
