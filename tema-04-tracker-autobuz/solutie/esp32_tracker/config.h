#pragma once

#include <Arduino.h>


const char* const WIFI_SSID = "YOUR_WIFI_SSID";
const char* const WIFI_PASSWORD = "YOUR_WIFI_PASSWORD";

const char* const BROKER_URI = "mqtt://control.aut.utcluj.ro:11188";
const char* const NTP_SERVER = "pool.ntp.org";

const char* const STUDENT = "Veres-Paul-Gabriel";

extern const char* const DEVICE_ID;

const int BUTTON_PIN = 9;
const int LED_PIN = 8;

const uint32_t LED_PERIOD_MS = 50;
const uint32_t WATCHDOG_PERIOD_MS = 1000;
const uint32_t MIN_INTERARRIVAL_MS = 1000;
const uint32_t DATA_TIMEOUT_MS = 60000;
const uint32_t BOARDED_HOLD_MS = 3000;

inline void make_topic(char* buf, size_t size, const char* kind) {
    snprintf(buf, size, "ssatr/%s/devices/%s/%s", STUDENT, DEVICE_ID, kind);
}