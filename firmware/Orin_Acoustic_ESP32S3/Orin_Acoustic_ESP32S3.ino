/*
 * Orin Acoustic DSP - ESP32-S3 BLE 5.0 Hardware Sync Firmware
 */
#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLEUtils.h>
#include <BLE2902.h>
#include <Preferences.h>

#define ORIN_DEVICE_NAME   "Orin-Acoustic-DSP"
#define ORIN_SERVICE_UUID  "4fafc201-1fb5-459e-8fcc-c5c9c331914b"
#define ORIN_RX_UUID       "beb5483e-36e1-4688-b7f5-ea07361b26a8"
#define ORIN_TX_UUID       "beb5483f-36e1-4688-b7f5-ea07361b26a8"

BLEServer* pServer = nullptr;
BLECharacteristic* pTxChar = nullptr;
Preferences prefs;
bool deviceConnected = false;
unsigned long lastTeleMs = 0;

void sendToApp(const String& msg) {
  if (!deviceConnected || pTxChar == nullptr) return;
  String out = msg + "\n";
  pTxChar->setValue((uint8_t*)out.c_str(), out.length());
  pTxChar->notify();
}

class OrinServerCallbacks : public BLEServerCallbacks {
  void onConnect(BLEServer* s) override { deviceConnected = true; }
  void onDisconnect(BLEServer* s) override {
    deviceConnected = false;
    delay(150);
    s->getAdvertising()->start();
  }
};

class OrinRxCallbacks : public BLECharacteristicCallbacks {
  void onWrite(BLECharacteristic* c) override {
    String rx = String(c->getValue().c_str());
    rx.trim();
    if (rx.length() == 0) return;

    if (rx == "ORIN_HELLO") {
      float tempC = temperatureRead();
      sendToApp("ORIN_OK|ESP32S3|LOAD:11|TEMP:" + String(tempC, 0));
    } else if (rx == "SYNC_ALL") {
      bool bypass = prefs.getBool("bypass", false);
      sendToApp("STATE|BYPASS:" + String(bypass ? 1 : 0));
    } else if (rx.startsWith("SET:")) {
      int eqIdx = rx.indexOf('=');
      if (eqIdx > 4) {
        prefs.putString(rx.substring(4, eqIdx).c_str(), rx.substring(eqIdx + 1));
      }
    } else if (rx.startsWith("CMD:")) {
      if (rx.substring(4).indexOf("Bypass") != -1) {
        bool nextBypass = !prefs.getBool("bypass", false);
        prefs.putBool("bypass", nextBypass);
        sendToApp("STATE|BYPASS:" + String(nextBypass ? 1 : 0));
      }
    }
  }
};

void setup() {
  Serial.begin(115200);
  prefs.begin("orin_dsp", false);

  BLEDevice::init(ORIN_DEVICE_NAME);
  BLEDevice::setMTU(247);
  pServer = BLEDevice::createServer();
  pServer->setCallbacks(new OrinServerCallbacks());

  BLEService* pService = pServer->createService(ORIN_SERVICE_UUID);
  pTxChar = pService->createCharacteristic(ORIN_TX_UUID, BLECharacteristic::PROPERTY_NOTIFY);
  pTxChar->addDescriptor(new BLE2902());

  BLECharacteristic* pRxChar = pService->createCharacteristic(
    ORIN_RX_UUID, BLECharacteristic::PROPERTY_WRITE | BLECharacteristic::PROPERTY_WRITE_NR
  );
  pRxChar->setCallbacks(new OrinRxCallbacks());

  pService->start();
  BLEAdvertising* pAdv = BLEDevice::getAdvertising();
  pAdv->addServiceUUID(ORIN_SERVICE_UUID);
  pAdv->setScanResponse(true);
  pAdv->start();
}

void loop() {
  if (deviceConnected && millis() - lastTeleMs >= 1500) {
    lastTeleMs = millis();
    float tempC = temperatureRead();
    sendToApp("TELE|LOAD:11|TEMP:" + String(tempC, 0));
  }
  delay(10);
}
