/*
 * BYD HUD Bridge - ESP32 BLE 接收端参考固件
 * 设备名：BYD-HUD-BLE
 * 服务  ：6E400001-B5A3-F393-E0A9-E50E24DCCA9E
 * 写特征：6E400002-B5A3-F393-E0A9-E50E24DCCA9E  (App -> ESP32, Write Without Response, 16 字节/帧)
 * 通知  ：6E400003-B5A3-F393-E0A9-E50E24DCCA9E  (ESP32 -> App, 可选，本固件暂未使用)
 *
 * 帧格式与经典蓝牙 SPP 版本完全相同：见 PROTOCOL.md（AA 55 + ... + CRC16 + 55 AA，共 16 字节）。
 * 依赖 Arduino-ESP32 自带的 BLEDevice / BLEServer / BLEUtils / BLE2902 库。
 */

#include <Arduino.h>
#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLEUtils.h>
#include <BLE2902.h>

static const char* DEVICE_NAME  = "BYD-HUD-BLE";
static const char* SERVICE_UUID = "6e400001-b5a3-f393-e0a9-e50e24dcca9e";
static const char* CHAR_RX_UUID = "6e400002-b5a3-f393-e0a9-e50e24dcca9e";
static const char* CHAR_TX_UUID = "6e400003-b5a3-f393-e0a9-e50e24dcca9e";

static const uint8_t FRAME_LEN = 16;
static const uint32_t FRAME_TIMEOUT_MS = 300;

BLEServer* server = nullptr;
BLECharacteristic* txChar = nullptr;
volatile bool bleConnected = false;

uint8_t buf[FRAME_LEN];
uint8_t bufLen = 0;
bool syncing = true;

uint32_t lastValidMs = 0;
uint8_t lastSeq = 0;
uint32_t framesOk = 0;
uint32_t framesBadCrc = 0;
uint32_t seqGaps = 0;

uint16_t crc16Ccitt(const uint8_t* data, uint16_t len) {
  uint16_t crc = 0xFFFF;
  for (uint16_t i = 0; i < len; i++) {
    crc ^= (uint16_t)data[i] << 8;
    for (uint8_t b = 0; b < 8; b++) {
      crc = (crc & 0x8000) ? ((crc << 1) ^ 0x1021) : (crc << 1);
    }
  }
  return crc;
}

void hudClear() {
  // TODO: 清空 HUD 显示（显示 "--" 或熄灭）
  Serial.println("HUD: CLEAR (no valid data)");
}

void hudShow(float speedKmh, uint8_t gear, uint8_t soc, uint16_t rangeKm) {
  // TODO: 替换为实际 HUD 驱动（如 U8G2 / TM1637 / 舵机）
  static uint32_t lastPrint = 0;
  if (millis() - lastPrint >= 100) {
    lastPrint = millis();
    Serial.printf("HUD: speed=%.1f km/h gear=%c soc=%u%% range=%u km\n",
                  speedKmh, gear <= 3 ? "PRND"[gear] : '-', soc, rangeKm);
  }
}

void processFrame(const uint8_t* f) {
  if (f[0] != 0xAA || f[1] != 0x55 || f[14] != 0x55 || f[15] != 0xAA) return;
  uint16_t crc = (uint16_t)f[12] | ((uint16_t)f[13] << 8);
  if (crc16Ccitt(f, 12) != crc) {
    framesBadCrc++;
    return;
  }

  uint8_t seq = f[2];
  uint8_t flags = f[3];
  if (framesOk > 0 && (uint8_t)(seq - lastSeq) != 1) seqGaps++;
  lastSeq = seq;
  framesOk++;

  bool valid = (flags & 0x01) != 0;
  if (!valid) {
    lastValidMs = 0;
    hudClear();
    return;
  }

  float speed = ((uint16_t)f[4] | ((uint16_t)f[5] << 8)) / 10.0f;
  uint8_t gear = f[6];
  uint8_t soc = f[7];
  uint16_t range = (uint16_t)f[8] | ((uint16_t)f[9] << 8);
  lastValidMs = millis();

  hudShow(speed, gear, soc, range);
}

void feedByte(uint8_t b) {
  if (syncing) {
    if (b == 0xAA) {
      buf[0] = b;
      bufLen = 1;
      syncing = false;
    }
    return;
  }
  buf[bufLen++] = b;
  if (bufLen == 2 && buf[1] != 0x55) {
    syncing = true;
    bufLen = 0;
    if (b == 0xAA) { buf[0] = b; bufLen = 1; syncing = false; }
    return;
  }
  if (bufLen >= FRAME_LEN) {
    processFrame(buf);
    bufLen = 0;
    syncing = true;
  }
}

class ServerCallbacks : public BLEServerCallbacks {
  void onConnect(BLEServer* s) override {
    bleConnected = true;
    Serial.println("BLE connected");
  }
  void onDisconnect(BLEServer* s) override {
    bleConnected = false;
    bufLen = 0;
    syncing = true;
    Serial.println("BLE disconnected, advertising again");
    BLEDevice::startAdvertising();
  }
};

class RxCallbacks : public BLECharacteristicCallbacks {
  void onWrite(BLECharacteristic* c) override {
    std::string v = c->getValue();
    for (size_t i = 0; i < v.size(); i++) feedByte((uint8_t)v[i]);
  }
};

void setup() {
  Serial.begin(115200);
  BLEDevice::init(DEVICE_NAME);
  server = BLEDevice::createServer();
  server->setCallbacks(new ServerCallbacks());

  BLEService* svc = server->createService(SERVICE_UUID);
  BLECharacteristic* rx = svc->createCharacteristic(
      CHAR_RX_UUID, BLECharacteristic::PROPERTY_WRITE | BLECharacteristic::PROPERTY_WRITE_NR);
  rx->setCallbacks(new RxCallbacks());
  txChar = svc->createCharacteristic(CHAR_TX_UUID, BLECharacteristic::PROPERTY_NOTIFY);
  txChar->addDescriptor(new BLE2902());
  svc->start();

  BLEAdvertising* adv = BLEDevice::getAdvertising();
  adv->addServiceUUID(SERVICE_UUID);
  adv->setScanResponse(true);
  adv->setMinPreferred(0x06);
  BLEDevice::startAdvertising();
  Serial.println("BYD-HUD-BLE ready, waiting for BLE connection...");
  hudClear();
}

void loop() {
  // 超时清空，防止断连/停发后 HUD 一直显示旧车速
  if (lastValidMs > 0 && millis() - lastValidMs > FRAME_TIMEOUT_MS) {
    lastValidMs = 0;
    hudClear();
  }

  static uint32_t lastStat = 0;
  if (millis() - lastStat >= 5000) {
    lastStat = millis();
    // 预留：可通过 txChar 通知把统计/状态回传给 App
    (void)txChar;
    Serial.printf("BLE connected=%d ok=%u badCrc=%u seqGap=%u\n",
                  (int)bleConnected, framesOk, framesBadCrc, seqGaps);
  }
}
