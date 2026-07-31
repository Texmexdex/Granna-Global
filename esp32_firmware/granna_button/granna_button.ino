/**
 * Granna Button — Aitrip ESP32-S3
 * ===============================
 *
 * A single large button on her table. Press it, and her phone opens the voice
 * dialer.
 *
 * The ESP32 is the BLE *client*: the Android app advertises, this connects to
 * it and writes "PRESS" to a characteristic.
 *
 * Wiring:
 *   Button: one side -> GPIO 13, other side -> GND
 *   Internal pull-up: the pin reads HIGH at rest and LOW when pressed.
 *
 * LED (GPIO 48, onboard):
 *   fast blink  - searching for the phone
 *   solid       - connected and ready
 *   double blink- press registered and sent
 *
 * ── Fixes in this version ──────────────────────────────────────────────────
 *
 *  1. pinMode() was never called for the button pin. Without INPUT_PULLUP the
 *     pin floats, so it reads as random noise: phantom presses, or none at all.
 *     This was almost certainly the cause of any unreliable button behaviour.
 *
 *  2. The disconnect check read `if (!connected && ...)`, which can only be
 *     true when we already believe we are disconnected. A dropped link was
 *     therefore never noticed and the button stopped working until a reboot.
 *
 *  3. It matched the phone by Bluetooth *name*, which forced the app to rename
 *     the phone's Bluetooth adapter system-wide. It now matches on the service
 *     UUID in the advertisement instead — more reliable, and the app no longer
 *     has to touch a setting that affects every other device she pairs.
 *
 *  4. A new ScanCallback was allocated on every scan and never freed.
 */

#include <BLEDevice.h>
#include <BLEClient.h>
#include <BLEScan.h>
#include <BLEAdvertisedDevice.h>

// ── Hardware ────────────────────────────────────────────────────────────────
#define BUTTON_PIN   13    // safe GPIO on the Aitrip ESP32-S3, not a strapping pin
#define LED_PIN      48    // onboard indicator

// ── Must match ButtonService.kt ─────────────────────────────────────────────
static BLEUUID SERVICE_UUID("12345678-1234-1234-1234-123456789abc");
static BLEUUID CHAR_UUID   ("12345678-1234-1234-1234-123456789abd");

// ── Timing ──────────────────────────────────────────────────────────────────
#define HOLD_MS            300   // how long the button must be held to count
#define RELEASE_MS         120   // how long it must be let go before re-arming
#define CONNECT_SETTLE_MS  2000  // ignore the button just after connecting
#define SCAN_SECONDS       5
#define RECONNECT_DELAY_MS 1500

// ── State ───────────────────────────────────────────────────────────────────
static BLEClient*             pClient      = nullptr;
static BLERemoteCharacteristic* pChar      = nullptr;
static BLEAdvertisedDevice*   targetDevice = nullptr;

static bool     connected    = false;
static bool     doConnect    = false;
static bool     wantScan     = true;
static uint32_t connectedAt  = 0;

// Button debouncing
static int      lastReading  = HIGH;
static uint32_t lowSince     = 0;
static uint32_t highSince    = 0;
static bool     armed        = true;   // false until the button is released again

// LED
static uint32_t ledBlinkUntil = 0;

// ── Connection callbacks ────────────────────────────────────────────────────
class ClientCallbacks : public BLEClientCallbacks {
    void onConnect(BLEClient* client) override {
        Serial.println("Connected to the phone.");
    }

    void onDisconnect(BLEClient* client) override {
        // Authoritative notification, rather than polling for it.
        Serial.println("Disconnected from the phone.");
        connected = false;
        pChar     = nullptr;
        wantScan  = true;
    }
};

static ClientCallbacks clientCallbacks;

// ── Scan callback ───────────────────────────────────────────────────────────
class ScanCallback : public BLEAdvertisedDeviceCallbacks {
    void onResult(BLEAdvertisedDevice device) override {
        // Match on the advertised service UUID. The device name is unreliable:
        // it is the phone's Bluetooth name, which belongs to her, not to us.
        if (device.haveServiceUUID() && device.isAdvertisingService(SERVICE_UUID)) {
            Serial.print("Found the Granna app on ");
            Serial.println(device.getAddress().toString().c_str());

            BLEDevice::getScan()->stop();

            if (targetDevice != nullptr) {
                delete targetDevice;   // the previous scan's copy
            }
            targetDevice = new BLEAdvertisedDevice(device);

            doConnect = true;
            wantScan  = false;
        }
    }
};

// Allocated once. The original created one of these per scan and leaked it.
static ScanCallback scanCallback;

// ── Connecting ──────────────────────────────────────────────────────────────
static bool connectToApp() {
    if (targetDevice == nullptr) return false;

    Serial.println("Connecting...");

    if (pClient == nullptr) {
        pClient = BLEDevice::createClient();
        pClient->setClientCallbacks(&clientCallbacks);
    }

    if (!pClient->connect(targetDevice)) {
        Serial.println("Connection failed.");
        return false;
    }

    BLERemoteService* service = pClient->getService(SERVICE_UUID);
    if (service == nullptr) {
        Serial.println("Service not found; disconnecting.");
        pClient->disconnect();
        return false;
    }

    pChar = service->getCharacteristic(CHAR_UUID);
    if (pChar == nullptr) {
        Serial.println("Characteristic not found; disconnecting.");
        pClient->disconnect();
        return false;
    }

    connected   = true;
    connectedAt = millis();
    Serial.println("Ready. The button will now open the dialer.");
    return true;
}

static void startScan() {
    Serial.println("Looking for the phone...");
    BLEScan* scan = BLEDevice::getScan();
    scan->setAdvertisedDeviceCallbacks(&scanCallback);
    scan->setActiveScan(true);      // also request the scan response
    scan->setInterval(100);
    scan->setWindow(99);
    scan->start(SCAN_SECONDS, false);
    scan->clearResults();
}

// ── Sending a press ─────────────────────────────────────────────────────────
static void sendPress() {
    if (!connected || pChar == nullptr) {
        Serial.println("Not connected — will look for the phone again.");
        wantScan = true;
        return;
    }

    if (!pChar->canWrite() && !pChar->canWriteNoResponse()) {
        Serial.println("Characteristic is not writable.");
        return;
    }

    Serial.println("PRESS -> phone");
    pChar->writeValue("PRESS", false);

    // Visible confirmation that the press was registered and sent. Without it
    // there is no way to tell a flat battery from a phone that isn't listening.
    ledBlinkUntil = millis() + 600;
}

// ── Setup ───────────────────────────────────────────────────────────────────
void setup() {
    Serial.begin(115200);
    delay(2000);                       // let USB serial come up
    Serial.println("=== Granna Button ===");

    // The line that was missing. Without it GPIO 13 floats and the button
    // either never fires or fires at random.
    pinMode(BUTTON_PIN, INPUT_PULLUP);
    pinMode(LED_PIN, OUTPUT);
    digitalWrite(LED_PIN, LOW);

    // Three blinks: powered up and running.
    for (int i = 0; i < 3; i++) {
        digitalWrite(LED_PIN, HIGH); delay(150);
        digitalWrite(LED_PIN, LOW);  delay(150);
    }

    BLEDevice::init("GrannaButton");
    wantScan = true;
}

// ── Main loop ───────────────────────────────────────────────────────────────
void loop() {
    // Connection management
    if (doConnect) {
        doConnect = false;
        if (!connectToApp()) {
            wantScan = true;
            delay(RECONNECT_DELAY_MS);
        }
    }

    // Catch a drop the callback missed (some stack versions are quiet about it).
    if (connected && pClient != nullptr && !pClient->isConnected()) {
        Serial.println("Link lost.");
        connected = false;
        pChar     = nullptr;
        wantScan  = true;
    }

    if (wantScan && !connected) {
        wantScan = false;
        startScan();
    }

    // LED: double blink after a press, solid when connected, blinking when not.
    uint32_t now = millis();
    if (now < ledBlinkUntil) {
        digitalWrite(LED_PIN, (now / 100) % 2 == 0 ? HIGH : LOW);
    } else if (connected) {
        digitalWrite(LED_PIN, HIGH);
    } else {
        digitalWrite(LED_PIN, (now / 400) % 2 == 0 ? HIGH : LOW);
    }

    // ── Button ──────────────────────────────────────────────────────────────
    // Held LOW for HOLD_MS to fire, then must be released for RELEASE_MS before
    // it can fire again. Long holds are common with a tremor, and must produce
    // exactly one press, not a stream of them.
    int reading = digitalRead(BUTTON_PIN);

    if (reading == LOW) {
        if (lastReading == HIGH) lowSince = now;

        if (armed && (now - lowSince) >= HOLD_MS) {
            armed = false;                              // one press per hold
            if ((now - connectedAt) > CONNECT_SETTLE_MS) {
                sendPress();
            } else {
                Serial.println("Ignoring press during connection settle.");
            }
        }
    } else {
        if (lastReading == LOW) highSince = now;
        if (!armed && (now - highSince) >= RELEASE_MS) {
            armed = true;                               // re-arm after release
        }
    }

    lastReading = reading;
    delay(10);
}
