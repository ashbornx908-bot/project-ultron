# Starter Robotics Bill of Materials & Safety Wiring (Phase 9 / Appendix J)

## Bill of Materials

| Component | Recommended Model | Function | Approx. Cost (INR / USD) |
| --- | --- | --- | --- |
| Microcontroller | ESP32 DevKit V1 | Wi-Fi/MQTT motion & LED controller | ~₹400 / ~$5 |
| Camera | ESP32-CAM (OV2640) | Snapshot & low-res MJPEG stream | ~₹650 / ~$8 |
| Pan-Tilt Servos | 2x MG996R / SG90 Metal Gear | 2-axis camera/head orientation | ~₹700 / ~$8.50 |
| Eye LED Ring | WS2812B NeoPixel (12 LED) | Crimson idle/listen/speak indicator | ~₹250 / ~$3 |
| Power Supply | 5V 3A Buck Converter | Dedicated servo rail (shared GND) | ~₹300 / ~$3.50 |
| Enclosure | 3D-Printed / Acrylic Frame | Safe mounting & wire strain relief | ~₹1,200 / ~$14 |

## Critical Electrical Safety Rules

1. **NEVER power servos from the ESP32 3.3V logic pin** — causes brownouts, resets, and servo jitter.
2. Feed both servos and the WS2812B ring from the **dedicated 5V 3A buck converter**.
3. Tie the buck converter **GND** directly to the ESP32 **GND** (common ground reference).
4. Wire a physical normally-open push-button between `GPIO 25` (`ESTOP_PIN`) and `GND` for hardware emergency stop.
5. Soft-clamp angles in firmware (`PAN: 20°–160°`, `TILT: 30°–150°`) and default to neutral `(90°, 90°)` on boot or `STOP_ALL`.
6. Focus strictly on safe, educational, assistive, and hobbyist/industrial robotics.

## Pin Map

| Signal | ESP32 Pin | Target |
| --- | --- | --- |
| Pan Servo PWM | `GPIO 18` | Pan servo signal wire |
| Tilt Servo PWM | `GPIO 19` | Tilt servo signal wire |
| NeoPixel DIN | `GPIO 23` | WS2812B 12-LED ring data (add 330Ω series resistor) |
| Hardware E-Stop | `GPIO 25` | Momentary button to `GND` (internal pull-up) |
| Common Ground | `GND` | Buck converter `GND` + servos `GND` + ring `GND` |
