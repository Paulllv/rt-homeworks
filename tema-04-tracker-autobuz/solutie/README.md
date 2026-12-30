# Rezolvare Tema 04 - Tracker personal de autobuz pe ESP32-C3

Proiectul urmareste in timp real pozitia autobuzelor CTP Cluj pentru o linie si o statie alese de utilizator. Aplicatia Java calculeaza distanta pana la statie si trimite starea pe MQTT catre o placa ESP32-C3, care semnalizeaza apropierea autobuzului prin LED si permite confirmarea urcarii din butonul BOOT.

## 1. Arhitectura sistemului

```mermaid
flowchart LR
    CTP["CTP Cluj live"]
    RMQ(("RabbitMQ<br/>control.aut.utcluj.ro:11156<br/>exchange: cluj.vehicles"))
    JAVA["Aplicatia Java<br/>(BusTrackerApp)"]
    MQTT(("Broker MQTT<br/>control.aut.utcluj.ro:11188"))
    ESP["ESP32-C3 Super Mini<br/>(FreeRTOS)"]

    CTP -- "JSON vehicule (fanout)" --> RMQ
    RMQ -- "coada: ssatr-ia-Veres-Paul-Gabriel" --> JAVA
    CTP -- "REST API: /api/lines, /api/line" --> JAVA
    JAVA -- "ssatr/Veres-Paul-Gabriel/devices/esp32-21cc70/commands" --> MQTT
    MQTT --> ESP
    ESP -- "ssatr/Veres-Paul-Gabriel/devices/esp32-21cc70/events" --> MQTT
    MQTT --> JAVA
```

### Ce face fiecare componenta

- Aplicatia Java (aplicatie-java):
    - Ia liniile, sensurile si lista de statii din API-ul REST CTP (/api/lines si /api/line?route_id=N).
    - Primeste pozitiile vehiculelor din RabbitMQ folosind o coada proprie (ssatr-ia-Veres-Paul-Gabriel) legata la exchange-ul fanout cluj.vehicles, ca sa nu imparta mesajele cu alti colegi.
    - Filtreaza vehiculele dupa linia si sensul ales si ignora pozitiile mai vechi de 120 s (pentru a nu folosi date ramase blocate).
    - Calculeaza distanta pe linia poligonala a statiilor (proiecteaza autobuzul pe cel mai apropiat segment al traseului si aduna distantele Haversine pe segmentele ramase pana la statia aleasa). Vehiculele care au trecut deja de statie sunt ignorate.
    - Alege cel mai apropiat autobuz si trimite pe MQTT, din 5 in 5 secunde, starea corespunzatoare (ARRIVING, APPROACHING, FAR sau NO_BUS).

- Placa ESP32-C3 (esp32_tracker) se ocupa doar de interactiunea cu utilizatorul si sincronizarea locala:
    - Primeste starea gata calculata pe MQTT (astfel nu incarca microcontrolerul cu JSON-uri mari sau calcule GPS).
    - Controleaza LED-ul in functie de stare, citeste butonul BOOT prin intrerupere si are un watchdog de 60 sec. ca sa treaca singura in NO_BUS daca se intrerupe conexiunea sau nu mai vin date.

## 2. Mesajele MQTT

Conexiunea se face pe brokerul control.aut.utcluj.ro:11188 (QoS 1), sub prefixul ssatr/Veres-Paul-Gabriel/devices/esp32-21cc70/.

- Java -> ESP32 (.../commands): BUS;STARE;DIST_M;LINIE;VEHICUL
    - Exemple: BUS;FAR;2888;5;325, BUS;APPROACHING;1398;5;330, BUS;NO_BUS;0;4S;-
    - Stari posibile:
        - IDLE - urmarire oprita (trimis cand utilizatorul apasa ENTER in consola)
        - NO_BUS - nu exista niciun autobuz activ raportat inaintea statiei in ultimele 120 s
        - FAR - distanta > 1500 m
        - APPROACHING - distanta intre 500 m si 1500 m
        - ARRIVING - distanta < 500 m
- ESP32 -> Java (.../events): BOARDED;DEVICE_ID;EPOCH_MS
    - Exemplu: BOARDED;esp32-21cc70;1798646608979
    - La primirea acestui mesaj, aplicatia Java afiseaza confirmarea si opreste publicarea actualizarilor.

## 3. Semnificatia LED-ului si a butonului BOOT

Am legat logica direct pe pinii placii ESP32-C3 Super Mini: LED-ul este pe GPIO 8 (activ-LOW, deci LOW il aprinde si HIGH il stinge), iar butonul BOOT este pe GPIO 9 (INPUT_PULLUP, citit pe front FALLING).

Am ales sa folosesc LED-ul ca indicator rapid de distanta, fara sa ma uit mereu in consola:
- Cand e stins (IDLE sau NO_BUS), nu urmaresc niciun autobuz sau nu apare niciunul activ inaintea statiei.
- La FAR (peste 1500 m), da un impuls scurt de 100 ms la fiecare 2 s, ca sa stiu ca linia e vie dar mai am de asteptat.
- La APPROACHING (500-1500 m), clipeste egal (250 ms aprins / 250 ms stins) - semnalul ca e momentul sa plec spre statie.
- La ARRIVING (sub 500 m), clipeste repede (100 ms aprins / 100 ms stins), pentru ca autobuzul intra imediat.
- Cand confirm urcarea (BOARDED), LED-ul ramane aprins continuu 3 s (timp in care blochez suprascrierea din MQTT ca sa vad clar confirmarea), apoi revine la IDLE.

Pentru butonul BOOT: cand urc in autobuz, apas scurt pe el, placa trece in BOARDED si trimite BOARDED;esp32-21cc70;epoch_ms pe topicul events, iar aplicatia Java opreste urmarirea.

## 4. Taskurile FreeRTOS de pe ESP32-C3

Aplicatia de pe placa (esp32_tracker.ino) foloseste o rutina de intrerupere, 3 taskuri FreeRTOS, o coada si un mutex:

- button_isr (ISR, FALLING): doar citeste tick-ul curent si trimite un ButtonEvent in coada button_queue prin xQueueSendFromISR. Nu face publicare MQTT sau operatii lente in intrerupere.
- button_task (prioritate 6, stack 4096 B, event-driven): asteapta evenimente din button_queue. Are prioritatea cea mai mare ca sa reactioneze imediat la apasare. Ignora apasarile repetate la mai putin de 1000 ms (MIN_INTERARRIVAL_MS pentru debounce), trece starea in BOARDED si publica evenimentul BOARDED;... pe MQTT.
- led_task (prioritate 4, stack 4096 B, periodic la 50 ms cu xTaskDelayUntil): actualizeaza LED-ul in functie de starea curenta si reseteaza BOARDED in IDLE dupa 3000 ms. Perioada de 50 ms este suficient de mica incat si clipirea rapida de 100 ms sa fie stabila.
- watchdog_task (prioritate 3, stack 4096 B, periodic la 1000 ms cu xTaskDelayUntil): verifica daca in starile active (FAR, APPROACHING, ARRIVING) au trecut mai mult de 60 s de la ultimul mesaj MQTT. Daca da, trece starea in NO_BUS.
- Sincronizare: structura globala g_data este protejata cu state_mutex, pentru ca este accesata atat de cele 3 taskuri, cat si din callback-ul MQTT command_received.

## 5. Cum se ruleaza

### ESP32-C3 (Arduino IDE)

1. Deschide solutie/esp32_tracker/esp32_tracker.ino in Arduino IDE.
2. Completeaza local datele Wi-Fi in config.h
   ```cpp
   const char* const WIFI_SSID = "YOUR_WIFI_SSID";
   const char* const WIFI_PASSWORD = "YOUR_WIFI_PASSWORD";
   ```
3. Selecteaza placa ESP32C3 Dev Module si portul serial, apoi fa Upload.
4. Deschide Serial Monitor la 115200 baud pentru a verifica conectarea la Wi-Fi, sincronizarea NTP si conectarea la MQTT.

### Aplicatia Java (IntelliJ IDEA sau Maven)

Credentialele se dau prin variabile de mediu:
- Obligatorii: CTP_API_KEY, RABBIT_USER, RABBIT_PASS
- Optionale (au valori implicite): STUDENT (Veres-Paul-Gabriel), DEVICE_ID (esp32-21cc70), RABBIT_HOST (control.aut.utcluj.ro), RABBIT_PORT (11156), RABBIT_QUEUE (ssatr-ia-Veres-Paul-Gabriel), MQTT_BROKER (tcp://control.aut.utcluj.ro:11188)

Din IntelliJ IDEA: deschide proiectul din solutie/aplicatie-java, seteaza variabilele de mediu in configuratia de rulare pentru ssatr.tracker.BusTrackerApp (CTP_API_KEY=...;RABBIT_USER=...;RABBIT_PASS=...) si ruleaza aplicatia.

Din terminal:
```bash
cd tema-04-tracker-autobuz/solutie/aplicatie-java
mvn compile exec:java -Dexec.mainClass="ssatr.tracker.BusTrackerApp"
```

La pornire introduci din consola route_id, sens si statie. Pentru oprire apesi ENTER in consola (sau butonul BOOT de pe placa pentru confirmarea urcarii).