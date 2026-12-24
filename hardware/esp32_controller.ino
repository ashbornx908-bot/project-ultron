/*
 * Project Ultron — ESP32 DevKit V1 Pan-Tilt & NeoPixel Eye Controller (Phase 9)
 * ----------------------------------------------------------------------------
 * Hardware Safety Rules (Blueprint Part 9 & Appendix B/J):
 *   1. NEVER power MG996R / SG90 servos from the ESP32 3.3V logic pin.
 *   2. Use a dedicated 5V 3A buck converter for servos & WS2812B LED ring
 *      with a SHARED GROUND (GND) connected to ESP32 GND.
 *   3. Wire a physical Hardware E-Stop push-button between ESTOP_PIN and GND
 *      to reset servos to safe neutral (90, 90) immediately.
 *
 * Libraries (Arduino Library Manager):
 *   - PubSubClient (MQTT)
 *   - ESP32Servo
 *   - Adafruit_NeoPixel
 *   - ArduinoJson
 */

#include <WiFi.h>
#include <PubSubClient.h>
#include <ESP32Servo.h>
#include <Adafruit_NeoPixel.h>
#include <ArduinoJson.h>

// ---- Operator Configuration (replace locally; never commit real credentials) ----
const char* WIFI_SSID     = "YOUR_WIFI_SSID";
const char* WIFI_PASSWORD = "YOUR_WIFI_PASSWORD";
const char* MQTT_BROKER   = "192.168.1.100";
const int   MQTT_PORT     = 1883;
const char* TOPIC_SERVO   = "ultron/servo";
const char* TOPIC_STATE   = "ultron/state";
const char* TOPIC_ESTOP   = "ultron/estop";

// ---- GPIO Pin Assignments ----
const int PAN_PIN      = 18;
const int TILT_PIN     = 19;
const int LED_PIN      = 23;
const int LED_COUNT    = 12;
const int ESTOP_PIN    = 25;  // Active LOW hardware emergency stop button

// ---- Soft Safety Bounds (Clamped Degrees) ----
const int PAN_MIN      = 20;
const int PAN_MAX      = 160;
const int TILT_MIN     = 30;
const int TILT_MAX     = 150;
const int NEUTRAL_PAN  = 90;
const int NEUTRAL_TILT = 90;

WiFiClient wifiClient;
PubSubClient mqtt(wifiClient);
Servo panServo;
Servo tiltServo;
Adafruit_NeoPixel ring(LED_COUNT, LED_PIN, NEO_GRB + NEO_KHZ800);

String currentMode = "idle";
bool estopActive = false;
unsigned long lastAnimMs = 0;
float phase = 0.0f;

int clampDeg(int val, int minDeg, int maxDeg) {
  if (val < minDeg) return minDeg;
  if (val > maxDeg) return maxDeg;
  return val;
}

void moveNeutral() {
  panServo.write(NEUTRAL_PAN);
  tiltServo.write(NEUTRAL_TILT);
}

void onMqttMessage(char* topic, byte* payload, unsigned int length) {
  String t = String(topic);
  String msg;
  for (unsigned int i = 0; i < length; i++) {
    msg += (char)payload[i];
  }

  if (t == TOPIC_ESTOP || msg.equalsIgnoreCase("STOP_ALL")) {
    estopActive = true;
    currentMode = "alert";
    moveNeutral();
    return;
  }

  if (t == TOPIC_STATE) {
    if (msg.equalsIgnoreCase("reset")) {
      estopActive = false;
      currentMode = "idle";
    } else {
      currentMode = msg;
      currentMode.toLowerCase();
    }
    return;
  }

  if (t == TOPIC_SERVO && !estopActive) {
    StaticJsonDocument<128> doc;
    if (deserializeJson(doc, msg) == DeserializationError::Ok) {
      int pan  = clampDeg(doc["pan"]  | NEUTRAL_PAN,  PAN_MIN,  PAN_MAX);
      int tilt = clampDeg(doc["tilt"] | NEUTRAL_TILT, TILT_MIN, TILT_MAX);
      panServo.write(pan);
      tiltServo.write(tilt);
    }
  }
}

void connectWifi() {
  WiFi.mode(WIFI_STA);
  WiFi.begin(WIFI_SSID, WIFI_PASSWORD);
  unsigned long start = millis();
  while (WiFi.status() != WL_CONNECTED && millis() - start < 15000) {
    delay(250);
  }
}

void reconnectMqtt() {
  if (mqtt.connected()) return;
  if (mqtt.connect("ultron-esp32-node")) {
    mqtt.subscribe(TOPIC_SERVO);
    mqtt.subscribe(TOPIC_STATE);
    mqtt.subscribe(TOPIC_ESTOP);
  }
}

void updateEyeRing() {
  unsigned long now = millis();
  if (now - lastAnimMs < 30) return;
  lastAnimMs = now;

  float speed = 0.08f;
  uint8_t r = 239, g = 28, b = 28;
  if (currentMode == "listening")      { speed = 0.14f; r = 248; g = 90;  b = 90; }
  else if (currentMode == "thinking")  { speed = 0.28f; r = 245; g = 140; b = 12; }
  else if (currentMode == "speaking")  { speed = 0.22f; r = 255; g = 45;  b = 45; }
  else if (currentMode == "alert")     { speed = 0.45f; r = 255; g = 0;   b = 0;  }

  phase += speed;
  float breath = 0.25f + 0.75f * (0.5f + 0.5f * sinf(phase));
  for (int i = 0; i < LED_COUNT; i++) {
    float wave = (currentMode == "thinking") ? (0.3f + 0.7f * (0.5f + 0.5f * sinf(phase + i * 0.55f))) : breath;
    ring.setPixelColor(i, ring.Color((uint8_t)(r * wave), (uint8_t)(g * wave), (uint8_t)(b * wave)));
  }
  ring.show();
}

void setup() {
  Serial.begin(115200);
  pinMode(ESTOP_PIN, INPUT_PULLUP);

  panServo.setPeriodHertz(50);
  tiltServo.setPeriodHertz(50);
  panServo.attach(PAN_PIN, 500, 2400);
  tiltServo.attach(TILT_PIN, 500, 2400);
  moveNeutral();

  ring.begin();
  ring.setBrightness(90);
  ring.show();

  connectWifi();
  mqtt.setServer(MQTT_BROKER, MQTT_PORT);
  mqtt.setCallback(onMqttMessage);
}

void loop() {
  // Physical E-stop overrides everything
  if (digitalRead(ESTOP_PIN) == LOW) {
    if (!estopActive) {
      estopActive = true;
      currentMode = "alert";
      moveNeutral();
      Serial.println("HARDWARE E-STOP ENGAGED");
    }
  }

  if (WiFi.status() == WL_CONNECTED) {
    reconnectMqtt();
    mqtt.loop();
  }
  updateEyeRing();
}
