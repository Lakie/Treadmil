// UART-сніфер для лінку «плата клавіатури ⇄ консоль R804».
// Тільки слухає: TX-піни UART не призначаються, у лінк нічого не передається.
//
// Канал A — RX3 (клавіатура → планшет), канал B — TX3 (планшет → клавіатура).
// Рівні лінку 5 V — на кожен вхід ставиться дільник 10k / 20k (див. README).
//
// Вивід у USB-серійний порт, по рядку на кадр:
//   A 12.345678 7 | 55 AA 01 02 03 04 05  |U.......|
//   канал, час у секундах від старту, кількість байтів, байти в hex.
// Службові рядки починаються з '#'.
//
// Команди (рядок + Enter):
//   a            — заново визначити швидкість обох каналів
//   b <baud>     — задати швидкість вручну (обом каналам)
//   f 8N1|8E1|8O1 — формат кадру
//   g <мс>       — пауза між кадрами (за замовчуванням 20 мс, 0 = авто)
//   s            — статистика
//   p            — перевірка входів (справність пінів)

#include <Arduino.h>
#include <algorithm>
#include <vector>
#include "esp_timer.h"

#ifndef PIN_A
#define PIN_A 4
#endif
#ifndef PIN_B
#define PIN_B 5
#endif

// Канал B потребує другого вільного апаратного UART:
//  - ESP32 / S3 (3 UART): Serial2;
//  - C3 / C6 з вбудованим USB (CDC on boot): Serial — це USB, тож UART0 вільний → Serial0;
//  - C3 з чипом CH340/CP2102: UART0 зайнятий мостом USB → лише канал A.
#if SOC_UART_NUM >= 3
#define HAS_CH_B 1
#define CH_B_UART Serial2
#elif ARDUINO_USB_CDC_ON_BOOT
#define HAS_CH_B 1
#define CH_B_UART Serial0
#else
#define HAS_CH_B 0
#endif

static const uint32_t kStdBauds[] = {1200,  2400,  4800,  9600,   14400, 19200,
                                     28800, 38400, 57600, 115200, 230400};

struct Channel {
  char name;
  int pin;
  HardwareSerial *uart;
  uint32_t baud = 0;
  uint8_t buf[256];
  size_t len = 0;
  int64_t frameStartUs = 0;
  int64_t lastByteUs = 0;
  uint32_t bytes = 0, frames = 0, errors = 0;
};

static Channel chA{'A', PIN_A, &Serial1};
#if HAS_CH_B
static Channel chB{'B', PIN_B, &CH_B_UART};
#endif
// Пауза, після якої починається новий кадр. Плата клавіатури шле байти з кроком ~5 мс,
// а між кадрами ~45 мс, тому за замовчуванням 20 мс. 0 — авто (3 символи).
static int64_t gGapUs = 20000;
static uint32_t gConfig = SERIAL_8N1;
static const char *gConfigName = "8N1";

// ---------- autobaud: найкоротший інтервал між фронтами ≈ 1 біт ----------
static const size_t kMaxEdges = 4000;
static volatile int64_t gEdgeLastUs = 0;
static volatile uint32_t gEdgeCount = 0;
static uint32_t *gIntervals = nullptr;

static void IRAM_ATTR onEdge() {
  int64_t now = esp_timer_get_time();
  if (gEdgeLastUs != 0 && gEdgeCount < kMaxEdges) {
    gIntervals[gEdgeCount++] = (uint32_t)(now - gEdgeLastUs);
  }
  gEdgeLastUs = now;
}

static uint32_t detectBaud(int pin, uint32_t windowMs) {
  if (!gIntervals) gIntervals = (uint32_t *)malloc(kMaxEdges * sizeof(uint32_t));
  gEdgeCount = 0;
  gEdgeLastUs = 0;
  pinMode(pin, INPUT);
  attachInterrupt(digitalPinToInterrupt(pin), onEdge, CHANGE);
  uint32_t t0 = millis();
  while (millis() - t0 < windowMs && gEdgeCount < kMaxEdges) delay(10);
  detachInterrupt(digitalPinToInterrupt(pin));

  uint32_t n = gEdgeCount;
  if (n < 20) {
    Serial.printf("# autobaud pin %d: замало фронтів (%u) — лінія мовчить?\n", pin, n);
    return 0;
  }
  std::vector<uint32_t> v(gIntervals, gIntervals + n);
  std::sort(v.begin(), v.end());
  // 5-й перцентиль відкидає поодинокі завади, але лишає справжні 1-бітні імпульси.
  uint32_t bitUs = v[n / 20];
  if (bitUs == 0) bitUs = 1;
  float est = 1e6f / bitUs;
  uint32_t best = kStdBauds[0];
  float bestErr = 1e9f;
  for (uint32_t b : kStdBauds) {
    float err = fabsf(est - b) / b;
    if (err < bestErr) { bestErr = err; best = b; }
  }
  Serial.printf("# autobaud pin %d: фронтів %u, біт ≈ %u мкс (≈%.0f бод) → %u бод (похибка %.0f%%)\n",
                pin, n, bitUs, est, best, bestErr * 100);
  return best;
}

// ---------- захоплення ----------
static void startUart(Channel &c) {
  c.uart->end();
  if (c.baud == 0) return;
  c.uart->setRxBufferSize(4096);
  // TX = -1: сніфер ніколи не передає в лінк.
  c.uart->begin(c.baud, gConfig, c.pin, -1);
  c.uart->onReceiveError([&c](hardwareSerial_error_t) { c.errors++; });
  Serial.printf("# канал %c: pin %d, %u бод, %s\n", c.name, c.pin, c.baud, gConfigName);
}

static void flushFrame(Channel &c) {
  if (c.len == 0) return;
  Serial.printf("%c %.6f %u |", c.name, c.frameStartUs / 1e6, (unsigned)c.len);
  for (size_t i = 0; i < c.len; i++) Serial.printf(" %02X", c.buf[i]);
  // ASCII-подання: у частини китайських доріжок протокол текстовий, напр. "[SETSPD:010]".
  Serial.print("  |");
  for (size_t i = 0; i < c.len; i++) Serial.print(isprint(c.buf[i]) ? (char)c.buf[i] : '.');
  Serial.print("|\n");
  c.frames++;
  c.len = 0;
}

static void pollChannel(Channel &c) {
  if (c.baud == 0) return;
  int64_t now = esp_timer_get_time();
  // Пауза > 3 символів (по 10–11 біт) — кінець кадру.
  int64_t gapUs = gGapUs ? gGapUs : (int64_t)(3 * 11 * 1e6 / c.baud) + 200;
  while (c.uart->available()) {
    int ch = c.uart->read();
    now = esp_timer_get_time();
    if (c.len > 0 && now - c.lastByteUs > gapUs) flushFrame(c);
    if (c.len == 0) c.frameStartUs = now;
    c.buf[c.len++] = (uint8_t)ch;
    c.lastByteUs = now;
    c.bytes++;
    if (c.len == sizeof(c.buf)) flushFrame(c);
  }
  if (c.len > 0 && now - c.lastByteUs > gapUs) flushFrame(c);
}

static void autobaudAll() {
  chA.baud = detectBaud(chA.pin, 1500);
  startUart(chA);
#if HAS_CH_B
  chB.baud = detectBaud(chB.pin, 1500);
  if (chB.baud == 0) chB.baud = chA.baud;  // планшет мовчить — слухаємо на швидкості каналу A
  startUart(chB);
#endif
}

static void printStats(Channel &c) {
  Serial.printf("# %c: %u бод, байтів %u, кадрів %u, помилок кадру/парності %u\n", c.name, c.baud,
                c.bytes, c.frames, c.errors);
}

// Перевірка входів: з від'єднаними проводами справний пін дає PU=1, PD=0.
static void pinTest(int pin) {
  pinMode(pin, INPUT_PULLUP);
  delay(5);
  int pu = digitalRead(pin);
  pinMode(pin, INPUT_PULLDOWN);
  delay(5);
  int pd = digitalRead(pin);
  pinMode(pin, INPUT);
  delay(5);
  int fl = digitalRead(pin);
  const char *verdict = (pu == 1 && pd == 0) ? "вільний, справний"
                        : (pu == pd)         ? (pu ? "притягнутий до 1 (зовнішня напруга або пошкодження)"
                                                   : "притягнутий до 0 (GND або пошкодження)")
                                             : "дивний стан";
  Serial.printf("# pin %d: PU=%d PD=%d без підтяжки=%d → %s\n", pin, pu, pd, fl, verdict);
}

static void handleCommand(String cmd) {
  cmd.trim();
  if (cmd == "a") {
    autobaudAll();
  } else if (cmd.startsWith("b ")) {
    uint32_t b = cmd.substring(2).toInt();
    chA.baud = b;
    startUart(chA);
#if HAS_CH_B
    chB.baud = b;
    startUart(chB);
#endif
  } else if (cmd.startsWith("f ")) {
    String f = cmd.substring(2);
    if (f == "8N1") { gConfig = SERIAL_8N1; gConfigName = "8N1"; }
    else if (f == "8E1") { gConfig = SERIAL_8E1; gConfigName = "8E1"; }
    else if (f == "8O1") { gConfig = SERIAL_8O1; gConfigName = "8O1"; }
    else { Serial.println("# формат: 8N1 | 8E1 | 8O1"); return; }
    startUart(chA);
#if HAS_CH_B
    startUart(chB);
#endif
  } else if (cmd.startsWith("g ")) {
    gGapUs = (int64_t)cmd.substring(2).toInt() * 1000;
    Serial.printf("# пауза між кадрами: %lld мс (0 = авто)\n", gGapUs / 1000);
  } else if (cmd == "p") {
    chA.uart->end();
    pinTest(chA.pin);
#if HAS_CH_B
    chB.uart->end();
    pinTest(chB.pin);
#endif
    startUart(chA);
#if HAS_CH_B
    startUart(chB);
#endif
  } else if (cmd == "s") {
    printStats(chA);
#if HAS_CH_B
    printStats(chB);
#endif
  } else if (cmd.length()) {
    Serial.println("# команди: a | b <baud> | f 8N1|8E1|8O1 | g <мс> | s | p");
  }
}

void setup() {
  Serial.begin(921600);
  delay(1500);
  Serial.printf("# uart-sniffer, канал A pin %d, канал B %s\n", PIN_A,
                HAS_CH_B ? String(PIN_B).c_str() : "немає на цьому чипі");
  autobaudAll();
}

void loop() {
  static String line;
  while (Serial.available()) {
    char ch = (char)Serial.read();
    if (ch == '\n' || ch == '\r') {
      if (line.length()) handleCommand(line);
      line = "";
    } else {
      line += ch;
    }
  }
  pollChannel(chA);
#if HAS_CH_B
  pollChannel(chB);
#endif
  static uint32_t lastStats = 0;
  if (millis() - lastStats > 10000) {
    lastStats = millis();
    printStats(chA);
#if HAS_CH_B
    printStats(chB);
#endif
  }
}
