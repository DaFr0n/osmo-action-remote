// Osmo bridge: a USB-serial to Bluetooth relay for DJI Osmo Action cameras.
//
// The ESP32 does not understand the camera protocol. The host (Mac or phone)
// builds every camera frame; this firmware only scans, connects, moves bytes
// between USB serial and the camera's GATT characteristics, and sends DJI's
// wake advertisement from the ESP32's fixed public address.
//
// Board: ESP32-C3 (also ESP32 / ESP32-S3). Library: NimBLE-Arduino 2.x.
// Serial: 115200 baud, one command per line, all binary as lowercase hex.
//
// Host -> bridge                     Bridge -> host
//   HELLO                              HELLO osmo-bridge <ver> <own-address>
//   SCAN <seconds>                     SCAN_RESULT <addr> <type> <rssi> <mfr-hex|-> <name>
//                                      SCAN_DONE
//   CONNECT <addr> [type]              LINK_UP <addr> <mtu> | ERR connect ...
//   DISCONNECT                         LINK_DOWN <reason>
//   TX <hex>                           OK TX | ERR ...
//                                      RX <hex>     (every notification from the camera)
//   ADDR public|random                 OK ADDR <mode> public=<addr> random=<addr>
//   WAKE <id-hex> [ms] [public|random]                 WAKE_DONE | ERR wake ...
//                                      LOG <text>, ERR <text>, READY (at boot)

// On a battery or power bank the same commands and answers travel over
// Bluetooth instead: the phone writes command lines to RELAY_COMMAND and gets
// the answer lines as notifications on RELAY_ANSWER. The link to the camera
// stays up when the phone leaves, so the ESP32 can hold a sleeping camera.
// USB commands turn the Bluetooth service off until USB has been idle a while.

#include <NimBLEDevice.h>

static const char* FW_VERSION = "6";
static const char* RELAY_NAME = "CamWake";  // without "Osmo": that is how the app recognises cameras
static const NimBLEUUID RELAY_SERVICE("6f736d6f-0001-4b57-8a11-0c3a5e1b7d20");
static const NimBLEUUID RELAY_COMMAND("6f736d6f-0003-4b57-8a11-0c3a5e1b7d20");
static const NimBLEUUID RELAY_ANSWER("6f736d6f-0004-4b57-8a11-0c3a5e1b7d20");
static const uint32_t USB_IDLE_MS = 60 * 1000;
#if CONFIG_IDF_TARGET_ESP32C3
static const int LED_PIN = 8;      // blue LED on a C3 SuperMini, lit when low
#else
static const int LED_PIN = -1;
#endif
static const NimBLEUUID SERVICE_UUID("fff0");
static const NimBLEUUID NOTIFY_UUID("fff4");
static const NimBLEUUID WRITE_UUID("fff5");

static NimBLEClient* client = nullptr;
static NimBLERemoteCharacteristic* writeChar = nullptr;
static QueueHandle_t rxQueue;      // notifications, handed from the BLE task to loop()
static QueueHandle_t eventQueue;   // short text events from BLE callbacks
static volatile bool scanning = false;
static volatile bool advertising = false;
static volatile uint16_t incomingHandle = BLE_HS_CONN_HANDLE_NONE;  // camera connecting to our wake advert

static QueueHandle_t commandQueue; // command bytes written by the phone, for loop()
static NimBLEServer* server = nullptr;
static NimBLEAdvertisementData relayData;
static NimBLECharacteristic* answerChar = nullptr;
static volatile uint16_t phone = BLE_HS_CONN_HANDLE_NONE;  // the phone, once it listens for answers
static volatile bool phoneIsNew = false;
static bool usbHost = false;       // USB commands are coming in: no Bluetooth service
static uint32_t lastUsb = 0;

struct RxChunk { uint16_t len; uint8_t data[512]; };
struct Event { char text[160]; };

static void led(bool on) { if (LED_PIN >= 0) digitalWrite(LED_PIN, on ? LOW : HIGH); }

// Answers go to whoever is listening. Used from loop() only.
class Out : public Print {
  uint8_t buf[240];
  size_t used = 0;
  void toPhone() {
    uint16_t to = phone;
    if (to != BLE_HS_CONN_HANDLE_NONE) {
      uint16_t mtu = server->getPeerMTU(to);
      size_t room = mtu > 23 ? mtu - 3 : 20;
      for (size_t off = 0; off < used; off += room) {
        size_t n = used - off < room ? used - off : room;
        // Fails while the send buffers are full; they empty within a few milliseconds.
        for (int i = 0; i < 100 && phone == to && !answerChar->notify(buf + off, n, to); i++) delay(5);
      }
    }
    used = 0;
  }
 public:
  using Print::write;
  size_t write(uint8_t c) override {
    if (usbHost) Serial.write(c);
    buf[used++] = c;
    if (c == '\n' || used == sizeof(buf)) toPhone();
    return 1;
  }
};
static Out out;

static void postEvent(const char* fmt, ...) {
  Event e;
  va_list ap; va_start(ap, fmt);
  vsnprintf(e.text, sizeof(e.text), fmt, ap);
  va_end(ap);
  xQueueSend(eventQueue, &e, 0);
}

static void printHex(const uint8_t* d, size_t n) {
  static const char* h = "0123456789abcdef";
  for (size_t i = 0; i < n; i++) { out.write(h[d[i] >> 4]); out.write(h[d[i] & 15]); }
}

static int hexToBytes(const String& s, uint8_t* out, int max) {
  int n = 0;
  for (int i = 0; i + 1 < (int)s.length() && n < max; i += 2) {
    char tmp[3] = { s[i], s[i + 1], 0 };
    out[n++] = (uint8_t)strtoul(tmp, nullptr, 16);
  }
  return n;
}

// ---------- scanning ----------

class ScanCb : public NimBLEScanCallbacks {
  void onResult(const NimBLEAdvertisedDevice* d) override {
    std::string mfr = d->haveManufacturerData() ? d->getManufacturerData() : std::string();
    bool dji = mfr.size() >= 3 && (uint8_t)mfr[0] == 0xAA && (uint8_t)mfr[1] == 0x08 && (uint8_t)mfr[2] != 0;
    std::string name = d->getName();
    bool osmo = name.find("Osmo") != std::string::npos || name.find("OA5") != std::string::npos;
    if (!dji && !osmo) return;
    char hex[80] = "-";
    if (!mfr.empty()) {
      size_t n = mfr.size() > 38 ? 38 : mfr.size();
      for (size_t i = 0; i < n; i++) sprintf(hex + i * 2, "%02x", (uint8_t)mfr[i]);
    }
    postEvent("SCAN_RESULT %s %u %d %s %s", d->getAddress().toString().c_str(), d->getAddress().getType(),
              d->getRSSI(), hex, name.empty() ? "-" : name.c_str());
  }
  void onScanEnd(const NimBLEScanResults&, int) override { scanning = false; postEvent("SCAN_DONE"); }
};
static ScanCb scanCb;

// ---------- connection ----------

class ClientCb : public NimBLEClientCallbacks {
  void onDisconnect(NimBLEClient*, int reason) override {
    writeChar = nullptr;
    postEvent("LINK_DOWN %d", reason);
  }
};
static ClientCb clientCb;

static void onNotify(NimBLERemoteCharacteristic*, uint8_t* data, size_t len, bool) {
  RxChunk c;
  c.len = len > sizeof(c.data) ? sizeof(c.data) : len;
  memcpy(c.data, data, c.len);
  xQueueSend(rxQueue, &c, 0);
}

static void doConnect(const String& addr, uint8_t type) {
  if (scanning) { NimBLEDevice::getScan()->stop(); scanning = false; }
  if (client && client->isConnected()) client->disconnect();
  if (!client) {
    client = NimBLEDevice::createClient();
    client->setClientCallbacks(&clientCb, false);
    client->setConnectTimeout(10 * 1000);
  }
  NimBLEAddress peer(std::string(addr.c_str()), type);
  if (!client->connect(peer)) { out.println("ERR connect failed"); return; }
  NimBLERemoteService* svc = client->getService(SERVICE_UUID);
  NimBLERemoteCharacteristic* notify = svc ? svc->getCharacteristic(NOTIFY_UUID) : nullptr;
  writeChar = svc ? svc->getCharacteristic(WRITE_UUID) : nullptr;
  if (!svc || !notify || !writeChar) { out.println("ERR connect service fff0/fff4/fff5 missing"); client->disconnect(); return; }
  if (!notify->subscribe(true, onNotify)) { out.println("ERR connect subscribe failed"); client->disconnect(); return; }
  out.printf("LINK_UP %s %u\n", addr.c_str(), client->getMTU());
}

static void doTx(const String& hex) {
  if (!writeChar || !client || !client->isConnected()) { out.println("ERR TX not connected"); return; }
  static uint8_t buf[1024];
  int n = hexToBytes(hex, buf, sizeof(buf));
  size_t chunk = client->getMTU() > 3 ? client->getMTU() - 3 : 20;
  for (int off = 0; off < n; off += chunk) {
    size_t len = (size_t)(n - off) < chunk ? (size_t)(n - off) : chunk;
    if (!writeChar->writeValue(buf + off, len, false)) { out.println("ERR TX write failed"); return; }
  }
  out.println("OK TX");
}

// ---------- wake advertisement ----------

static int advEvent(struct ble_gap_event* ev, void*) {
  if (ev->type == BLE_GAP_EVENT_ADV_COMPLETE) {
    advertising = false;
    postEvent("LOG wake adv complete reason=%d", ev->adv_complete.reason);
  }
  // DJI-Remote accepts a connection that arrives on the wake advert (the camera
  // may connect back to the remote as part of waking). Keep it and report it.
  if (ev->type == BLE_GAP_EVENT_CONNECT) {
    if (ev->connect.status != 0) {
      postEvent("LOG incoming connect failed status=%d", ev->connect.status);
    } else {
      ble_gap_conn_desc d;
      if (ble_gap_conn_find(ev->connect.conn_handle, &d) == 0) {
        const uint8_t* a = d.peer_id_addr.val;
        postEvent("LOG incoming connect handle=%u from %02x:%02x:%02x:%02x:%02x:%02x type=%u",
                  ev->connect.conn_handle, a[5], a[4], a[3], a[2], a[1], a[0], d.peer_id_addr.type);
      }
      incomingHandle = ev->connect.conn_handle;
    }
  }
  if (ev->type == BLE_GAP_EVENT_DISCONNECT) {
    postEvent("LOG incoming link down reason=%d", ev->disconnect.reason);
    incomingHandle = BLE_HS_CONN_HANDLE_NONE;
  }
  return 0;
}

// Raw packet exactly as in DJI's demo: 0A FF 'W' 'K' 'P' <id reversed>, no Flags field,
// connectable undirected (ADV_IND), from the public address.
static void doWake(const String& idHex, uint32_t ms, uint8_t ownType) {
  uint8_t id[6];
  if (hexToBytes(idHex, id, 6) != 6) { out.println("ERR wake id must be 12 hex chars"); return; }
  if (scanning) { NimBLEDevice::getScan()->stop(); scanning = false; }
  NimBLEDevice::getAdvertising()->stop();
  led(true);
  uint8_t adv[11] = { 0x0A, 0xFF, 'W', 'K', 'P' };
  for (int i = 0; i < 6; i++) adv[5 + i] = id[5 - i];
  int rc = ble_gap_adv_set_data(adv, sizeof(adv));
  if (rc != 0) { out.printf("ERR wake set_data rc=%d\n", rc); return; }
  ble_gap_adv_params p = {};
  p.conn_mode = BLE_GAP_CONN_MODE_UND;
  p.disc_mode = BLE_GAP_DISC_MODE_GEN;
  p.itvl_min = 0x20;   // 20 ms
  p.itvl_max = 0x40;   // 40 ms
  advertising = true;
  rc = ble_gap_adv_start(ownType, nullptr, ms, &p, advEvent, nullptr);
  if (rc != 0) { advertising = false; out.printf("ERR wake adv_start rc=%d\n", rc); return; }
  out.print("LOG wake advertising ");
  printHex(adv, sizeof(adv));
  out.printf(" for %lu ms from %s address\n", (unsigned long)ms, ownType == BLE_OWN_ADDR_RANDOM ? "random" : "public");
  uint32_t until = millis() + ms + 500;
  while (advertising && millis() < until) delay(20);
  if (advertising) { ble_gap_adv_stop(); advertising = false; }
  out.println("WAKE_DONE");
}

// ---------- Bluetooth service for the phone ----------

class CommandCb : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* c, NimBLEConnInfo&) override {
    NimBLEAttValue v = c->getValue();
    RxChunk r;
    r.len = v.length() > sizeof(r.data) ? sizeof(r.data) : v.length();
    memcpy(r.data, v.data(), r.len);
    xQueueSend(commandQueue, &r, 0);
  }
};
static CommandCb commandCb;

class AnswerCb : public NimBLECharacteristicCallbacks {
  void onSubscribe(NimBLECharacteristic*, NimBLEConnInfo& info, uint16_t value) override {
    if (value & 1) { phoneIsNew = true; phone = info.getConnHandle(); }
    else if (phone == info.getConnHandle()) phone = BLE_HS_CONN_HANDLE_NONE;
  }
};
static AnswerCb answerCb;

class ServerCb : public NimBLEServerCallbacks {
  void onDisconnect(NimBLEServer*, NimBLEConnInfo& info, int) override {
    if (phone == info.getConnHandle()) phone = BLE_HS_CONN_HANDLE_NONE;
  }
};
static ServerCb serverCb;

static void relayLoop() {
  if (usbHost && millis() - lastUsb > USB_IDLE_MS && !(client && client->isConnected())) usbHost = false;
  // Lit while the phone is connected, a short blink every 3 s while waiting for it.
  led(phone != BLE_HS_CONN_HANDLE_NONE || (!usbHost && millis() % 3000 < 40));
  static uint32_t last = 0;
  if (usbHost || millis() - last < 500) return;
  last = millis();
  NimBLEAdvertising* a = NimBLEDevice::getAdvertising();
  if (!a->isAdvertising() && server->getConnectedCount() == 0) {
    // The wake advertisement has overwritten the data, so set it again.
    a->setAdvertisementData(relayData);
    a->start();
  }
}

// ---------- command loop ----------

static void handle(String line, bool usb) {
  line.trim();
  if (line.isEmpty()) return;
  if (usb) {
    lastUsb = millis();
    if (!usbHost) { usbHost = true; NimBLEDevice::getAdvertising()->stop(); }
  }
  int sp = line.indexOf(' ');
  String cmd = sp < 0 ? line : line.substring(0, sp);
  String rest = sp < 0 ? String() : line.substring(sp + 1);
  cmd.toUpperCase();

  if (cmd == "HELLO") {
    out.printf("HELLO osmo-bridge %s %s\n", FW_VERSION, NimBLEDevice::getAddress().toString().c_str());
  } else if (cmd == "SCAN") {
    uint32_t sec = rest.isEmpty() ? 6 : rest.toInt();
    NimBLEScan* s = NimBLEDevice::getScan();
    s->clearResults();
    scanning = s->start(sec * 1000, false, true);
    if (!scanning) out.println("ERR scan start failed");
  } else if (cmd == "CONNECT") {
    int sp2 = rest.indexOf(' ');
    String addr = sp2 < 0 ? rest : rest.substring(0, sp2);
    uint8_t type = sp2 < 0 ? BLE_ADDR_PUBLIC : (uint8_t)rest.substring(sp2 + 1).toInt();
    doConnect(addr, type);
  } else if (cmd == "DISCONNECT") {
    if (client && client->isConnected()) client->disconnect(); else out.println("LINK_DOWN 0");
  } else if (cmd == "TX") {
    doTx(rest);
  } else if (cmd == "ADDR") {
    // Own address used for scanning/connecting. The wake advert always uses the public address.
    // Avinox (wakes the Action 5 Pro) connects from a random static address and switches to public only to wake.
    rest.toLowerCase();
    uint8_t t = rest == "random" ? BLE_OWN_ADDR_RANDOM : BLE_OWN_ADDR_PUBLIC;
    if (!NimBLEDevice::setOwnAddrType(t)) { out.println("ERR addr"); return; }
    ble_addr_t pub{}, rnd{};
    ble_hs_id_copy_addr(BLE_ADDR_PUBLIC, pub.val, nullptr);
    ble_hs_id_copy_addr(BLE_ADDR_RANDOM, rnd.val, nullptr);
    out.printf("OK ADDR %s public=%s random=%s\n", t == BLE_OWN_ADDR_RANDOM ? "random" : "public",
                  NimBLEAddress(pub).toString().c_str(), NimBLEAddress(rnd).toString().c_str());
  } else if (cmd == "WAKE") {
    int sp2 = rest.indexOf(' ');
    String id = sp2 < 0 ? rest : rest.substring(0, sp2);
    String tail = sp2 < 0 ? String() : rest.substring(sp2 + 1);
    int sp3 = tail.indexOf(' ');
    uint32_t ms = tail.isEmpty() ? 3000 : (sp3 < 0 ? tail : tail.substring(0, sp3)).toInt();
    String addr = sp3 < 0 ? String() : tail.substring(sp3 + 1);
    addr.trim(); addr.toLowerCase();
    doWake(id, ms ? ms : 3000, addr == "random" ? BLE_OWN_ADDR_RANDOM : BLE_OWN_ADDR_PUBLIC);
  } else {
    out.printf("ERR unknown command %s\n", cmd.c_str());
  }
}

void setup() {
  if (LED_PIN >= 0) { pinMode(LED_PIN, OUTPUT); led(false); }
  Serial.begin(115200);
  Serial.setTimeout(10);
  rxQueue = xQueueCreate(16, sizeof(RxChunk));
  eventQueue = xQueueCreate(32, sizeof(Event));
  commandQueue = xQueueCreate(8, sizeof(RxChunk));
  NimBLEDevice::init("osmo-bridge");
  NimBLEDevice::setOwnAddrType(BLE_OWN_ADDR_PUBLIC);
  NimBLEDevice::setMTU(247);
  // Registers the GAP/GATT services; DJI cameras discover them on the remote.
  server = NimBLEDevice::createServer();
  server->advertiseOnDisconnect(false);  // relayLoop() decides
  NimBLEService* relay = server->createService(RELAY_SERVICE);
  server->setCallbacks(&serverCb, false);
  relay->createCharacteristic(RELAY_COMMAND, NIMBLE_PROPERTY::WRITE)->setCallbacks(&commandCb);
  answerChar = relay->createCharacteristic(RELAY_ANSWER, NIMBLE_PROPERTY::NOTIFY);
  answerChar->setCallbacks(&answerCb);
  relayData.setFlags(BLE_HS_ADV_F_DISC_GEN | BLE_HS_ADV_F_BREDR_UNSUP);
  relayData.addServiceUUID(RELAY_SERVICE);
  relayData.setName(RELAY_NAME);
  NimBLEDevice::getAdvertising()->setMinInterval(320);  // 200 ms
  NimBLEDevice::getAdvertising()->setMaxInterval(480);  // 300 ms
  NimBLEScan* s = NimBLEDevice::getScan();
  s->setScanCallbacks(&scanCb, false);
  s->setActiveScan(true);
  s->setInterval(100);
  s->setWindow(99);
  Serial.printf("READY osmo-bridge %s %s\n", FW_VERSION, NimBLEDevice::getAddress().toString().c_str());
}

static void feed(String& line, char c, bool usb) {
  if (c == '\n' || c == '\r') { if (line.length()) { handle(line, usb); line = ""; } }
  else if (line.length() < 2200) line += c;
}

void loop() {
  static String usbLine, phoneLine;
  while (Serial.available()) feed(usbLine, (char)Serial.read(), true);
  RxChunk c;
  if (phoneIsNew) { phoneIsNew = false; phoneLine = ""; }
  while (xQueueReceive(commandQueue, &c, 0) == pdTRUE) {
    for (int i = 0; i < c.len; i++) feed(phoneLine, (char)c.data[i], false);
  }
  while (xQueueReceive(rxQueue, &c, 0) == pdTRUE) {
    out.print("RX ");
    printHex(c.data, c.len);
    out.println();
  }
  Event e;
  while (xQueueReceive(eventQueue, &e, 0) == pdTRUE) out.println(e.text);
  relayLoop();
  delay(2);
}
