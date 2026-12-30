#include "config.h"
#include "connection.h"
#include <string.h>
#include <stdlib.h>

enum TrackerState {
    STATE_IDLE,
    STATE_NO_BUS,
    STATE_FAR,
    STATE_APPROACHING,
    STATE_ARRIVING,
    STATE_BOARDED
};

const char* const STATE_NAMES[] = {
    "IDLE", "NO_BUS", "FAR", "APPROACHING", "ARRIVING", "BOARDED"
};

struct TrackerData {
    TrackerState state;
    int distance_m;
    uint32_t last_update_ms;
    uint32_t boarded_ms;
};

struct ButtonEvent {
    uint32_t press_ms;
};

static TrackerData g_data = {STATE_IDLE, 0, 0, 0};
static SemaphoreHandle_t state_mutex = NULL;
static QueueHandle_t button_queue = NULL;

void IRAM_ATTR button_isr(void) {
    ButtonEvent ev;
    ev.press_ms = (uint32_t)(xTaskGetTickCountFromISR() * portTICK_PERIOD_MS);
    BaseType_t woken = pdFALSE;
    xQueueSendFromISR(button_queue, &ev, &woken);
    portYIELD_FROM_ISR(woken);
}

void button_task(void* pvParameters) {
    (void)pvParameters;
    ButtonEvent ev;
    uint32_t last_accepted_ms = 0;
    bool has_accepted = false;

    for (;;) {
        if (xQueueReceive(button_queue, &ev, portMAX_DELAY) == pdTRUE) {
            uint32_t dt = ev.press_ms - last_accepted_ms;
            if (has_accepted && dt < MIN_INTERARRIVAL_MS) {
                continue;
            }

            last_accepted_ms = ev.press_ms;
            has_accepted = true;

            if (xSemaphoreTake(state_mutex, portMAX_DELAY) == pdTRUE) {
                g_data.state = STATE_BOARDED;
                g_data.boarded_ms = millis();
                xSemaphoreGive(state_mutex);
            }

            char msg[96];
            snprintf(msg, sizeof(msg), "BOARDED;%s;%lld", DEVICE_ID, (long long)epoch_ms());
            mqtt_publish("events", msg);
            Serial.printf("[btn] %s\n", msg);
        }
    }
}

void led_task(void* pvParameters) {
    (void)pvParameters;
    TickType_t last_wake = xTaskGetTickCount();
    const TickType_t period = pdMS_TO_TICKS(LED_PERIOD_MS);

    for (;;) {
        TrackerData snap;
        uint32_t now = millis();

        if (xSemaphoreTake(state_mutex, portMAX_DELAY) == pdTRUE) {
            if (g_data.state == STATE_BOARDED && (now - g_data.boarded_ms >= BOARDED_HOLD_MS)) {
                g_data.state = STATE_IDLE;
            }
            snap = g_data;
            xSemaphoreGive(state_mutex);
        }

        bool led_on = false;
        switch (snap.state) {
            case STATE_IDLE:
            case STATE_NO_BUS:
            led_on = false;
            break;
            case STATE_FAR:
            led_on = (now % 2000) < 100;
            break;
            case STATE_APPROACHING:
            led_on = (now % 500) < 250;
            break;
            case STATE_ARRIVING:
            led_on = (now % 200) < 100;
            break;
            case STATE_BOARDED:
            led_on = true;
            break;
        }

        digitalWrite(LED_PIN, led_on ? LOW : HIGH);
        xTaskDelayUntil(&last_wake, period);
    }
}

void watchdog_task(void* pvParameters) {
    (void)pvParameters;
    TickType_t last_wake = xTaskGetTickCount();
    const TickType_t period = pdMS_TO_TICKS(WATCHDOG_PERIOD_MS);

    for (;;) {
        uint32_t now = millis();
        bool timed_out = false;

        if (xSemaphoreTake(state_mutex, portMAX_DELAY) == pdTRUE) {
            bool tracking = (g_data.state == STATE_FAR ||
            g_data.state == STATE_APPROACHING ||
            g_data.state == STATE_ARRIVING);
            if (tracking && (now - g_data.last_update_ms > DATA_TIMEOUT_MS)) {
                g_data.state = STATE_NO_BUS;
                timed_out = true;
            }
            xSemaphoreGive(state_mutex);
        }

        if (timed_out) {
            Serial.println("[wdg] NO_BUS");
        }

        xTaskDelayUntil(&last_wake, period);
    }
}

void command_received(const char* text) {
    if (strncmp(text, "BUS;", 4) != 0) {
        return;
    }

    char buf[96];
    strncpy(buf, text + 4, sizeof(buf) - 1);
    buf[sizeof(buf) - 1] = '\0';

    char* status_str = strtok(buf, ";");
    char* dist_str = strtok(NULL, ";");
    if (status_str == NULL) return;

    TrackerState new_state = STATE_NO_BUS;
    if (strcmp(status_str, "IDLE") == 0) new_state = STATE_IDLE;
    else if (strcmp(status_str, "NO_BUS") == 0) new_state = STATE_NO_BUS;
    else if (strcmp(status_str, "FAR") == 0) new_state = STATE_FAR;
    else if (strcmp(status_str, "APPROACHING") == 0) new_state = STATE_APPROACHING;
    else if (strcmp(status_str, "ARRIVING") == 0) new_state = STATE_ARRIVING;

    int dist_m = (dist_str != NULL) ? atoi(dist_str) : 0;

    if (state_mutex != NULL && xSemaphoreTake(state_mutex, pdMS_TO_TICKS(50)) == pdTRUE) {
        if (g_data.state != STATE_BOARDED) {
            g_data.state = new_state;
            g_data.distance_m = dist_m;
            g_data.last_update_ms = millis();
        }
        xSemaphoreGive(state_mutex);
    }

    Serial.printf("[tracker] %s %dm\n", STATE_NAMES[new_state], dist_m);
}

void setup() {
    Serial.begin(115200);
    Serial.setTxTimeoutMs(0);
    uint32_t t = millis();
    while (!Serial && millis() - t < 3000) delay(10);
    delay(200);
    Serial.printf("tracker %s %s\n", STUDENT, DEVICE_ID);

    pinMode(LED_PIN, OUTPUT);
    digitalWrite(LED_PIN, HIGH);
    pinMode(BUTTON_PIN, INPUT_PULLUP);

    wifi_connect();
    time_sync();

    state_mutex = xSemaphoreCreateMutex();
    button_queue = xQueueCreate(16, sizeof(ButtonEvent));

    mqtt_start();

    xTaskCreate(button_task,   "button",   4096, NULL, 6, NULL);
    xTaskCreate(led_task,      "led",      4096, NULL, 4, NULL);
    xTaskCreate(watchdog_task, "watchdog", 4096, NULL, 3, NULL);

    attachInterrupt(digitalPinToInterrupt(BUTTON_PIN), button_isr, FALLING);
}

void loop() {
    delay(1000);
}