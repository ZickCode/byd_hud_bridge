/*
 * BYD HUD Bridge - ESP32 经典蓝牙 SPP 接收端参考固件
 * 设备名：BYD-HUD-SPP，UUID：00001101-0000-1000-8000-00805F9B34FB
 * 配套协议见 PROTOCOL.md（16 字节固定帧 + CRC16-CCITT）
 *
 * 默认把解析结果打印到串口，方便先验证链路；
 * 实际接 HUD 时，把 hudShow*() 换成你的 OLED / 数码管 / 舵机驱动即可。
 */

#include <Arduino.h>
#include <BluetoothSerial.h>

BluetoothSerial SerialBT;

static const uint8_t FRAME_LEN = 16;
static const uint32_t FRAME_TIMEOUT_MS = 300;

uint8_t buf[FRAME_LEN];
uint8_t bufLen = 0;
bool syncing = true;

uint32_t lastValidMs = 0;
uint16_t lastSeq = 0;
uint32_t framesOk = 0;
uint32_t framesBadCrc = 0;
uint32_t seqGaps = 0;

uint16_t crc16Ccitt(const uint8_t *data, uint16_t len) {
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
                  speedKmh, "PRND"[gear & 0x03], soc, rangeKm);
  }
}

void processFrame(const uint8_t *f) {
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
  bool fromTest = (flags & 0x02) != 0;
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
  (void)fromTest;
}

void setup() {
  Serial.begin(115200);
  SerialBT.begin("BYD-HUD-SPP"); // 从机模式，等待手机/车机发起 SPP 连接
  Serial.println("BYD-HUD-SPP ready, waiting for SPP connection...");
  hudClear();
}

void loop() {
  while (SerialBT.available()) {
    uint8_t b = SerialBT.read();
    if (syncing) {
      if (b == 0xAA) {
        buf[0] = b;
        bufLen = 1;
        syncing = false;
      }
      continue;
    }
    buf[bufLen++] = b;
    if (bufLen == 2 && buf[1] != 0x55) {
      // 重新同步：若当前字节是 0xAA，则它可能是新的帧头
      syncing = true;
      bufLen = 0;
      if (b == 0xAA) { buf[0] = b; bufLen = 1; syncing = false; }
      continue;
    }
    if (bufLen >= FRAME_LEN) {
      processFrame(buf);
      bufLen = 0;
      syncing = true;
    }
  }

  // 超时清空，防止蓝牙断连后 HUD 一直显示旧车速
  if (lastValidMs > 0 && millis() - lastValidMs > FRAME_TIMEOUT_MS) {
    lastValidMs = 0;
    hudClear();
  }

  static uint32_t lastStat = 0;
  if (millis() - lastStat >= 5000) {
    lastStat = millis();
    Serial.printf("SPP connected=%d ok=%u badCrc=%u seqGap=%u\n",
                  (int)SerialBT.hasClient(), framesOk, framesBadCrc, seqGaps);
  }
}
