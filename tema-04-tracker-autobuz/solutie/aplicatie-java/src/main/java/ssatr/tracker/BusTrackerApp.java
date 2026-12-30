package ssatr.tracker;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallback;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public class BusTrackerApp {

    private static final String API_BASE = "https://control.aut.utcluj.ro/publictransport";
    private static final String EXCHANGE_NAME = "cluj.vehicles";
    private static final long VEHICLE_EXPIRE_MS = 120_000;

    record VehiclePos(int id, String label, String tripId, double lat, double lon, long seenAtMs) {}
    record LatLon(double lat, double lon) {}

    public static void main(String[] args) throws Exception {
        String apiKey = requireEnv("CTP_API_KEY");
        String rabbitUser = requireEnv("RABBIT_USER");
        String rabbitPass = requireEnv("RABBIT_PASS");

        String rabbitHost = envOrDefault("RABBIT_HOST", "control.aut.utcluj.ro");
        int rabbitPort = Integer.parseInt(envOrDefault("RABBIT_PORT", "11156"));
        String student = envOrDefault("STUDENT", "Veres-Paul-Gabriel");
        String queueName = envOrDefault("RABBIT_QUEUE", "ssatr-ia-" + student);
        String mqttBroker = envOrDefault("MQTT_BROKER", "tcp://control.aut.utcluj.ro:11188");
        String deviceId = envOrDefault("DEVICE_ID", "esp32-21cc70");

        HttpClient http = HttpClient.newHttpClient();
        Scanner scanner = new Scanner(System.in, StandardCharsets.UTF_8);

        JSONObject linesResp = getJson(http, API_BASE + "/api/lines", apiKey);
        JSONArray lines = linesResp.getJSONArray("lines");

        for (int i = 0; i < lines.length(); i++) {
            JSONObject l = lines.getJSONObject(i);
            System.out.printf("route_id=%-4d | %-6s | %s (%s)%n",
                    l.getInt("route_id"),
                    l.optString("line", "?"),
                    l.optString("name", ""),
                    l.optString("type", ""));
        }

        System.out.print("\nroute_id: ");
        int chosenRouteId = Integer.parseInt(scanner.nextLine().trim());

        JSONObject lineDetail = getJson(http, API_BASE + "/api/line?route_id=" + chosenRouteId, apiKey);
        String lineName = lineDetail.optString("line", String.valueOf(chosenRouteId));
        JSONArray directions = lineDetail.getJSONArray("directions");

        for (int i = 0; i < directions.length(); i++) {
            JSONObject d = directions.getJSONObject(i);
            System.out.printf("[%d] %s (%s)%n", i, d.optString("headsign", "?"), d.optString("trip_id", ""));
        }
        System.out.print("sens: ");
        int dirIdx = Integer.parseInt(scanner.nextLine().trim());
        JSONObject chosenDir = directions.getJSONObject(dirIdx);
        String chosenTripId = chosenDir.optString("trip_id", "");

        JSONArray stops = chosenDir.getJSONArray("stops");
        List<LatLon> routePoints = new ArrayList<>();
        for (int i = 0; i < stops.length(); i++) {
            JSONObject s = stops.getJSONObject(i);
            routePoints.add(new LatLon(s.getDouble("lat"), s.getDouble("lon")));
            System.out.printf("[%2d] %s%n", i, s.optString("name", "?"));
        }
        System.out.print("statie: ");
        int stopIdx = Integer.parseInt(scanner.nextLine().trim());
        JSONObject chosenStop = stops.getJSONObject(stopIdx);

        String stopName = chosenStop.optString("name", "Statie");
        double totalRouteM = polylineLengthMeters(routePoints);

        System.out.printf("Linia %s -> %s (lungime traseu aprox.: %.0f m)%n", lineName, stopName, totalRouteM);

        String cmdTopic = String.format("ssatr/%s/devices/%s/commands", student, deviceId);
        String evtTopic = String.format("ssatr/%s/devices/%s/events", student, deviceId);

        MqttClient mqtt = new MqttClient(mqttBroker, "tracker-" + student + "-" + System.currentTimeMillis());
        MqttConnectOptions mqttOpts = new MqttConnectOptions();
        mqttOpts.setAutomaticReconnect(true);
        mqttOpts.setCleanSession(true);

        AtomicBoolean boarded = new AtomicBoolean(false);
        mqtt.setCallback(new MqttCallback() {
            @Override
            public void connectionLost(Throwable cause) {
                System.err.println("MQTT disconnect: " + cause.getMessage());
            }

            @Override
            public void messageArrived(String topic, MqttMessage message) {
                String payload = new String(message.getPayload(), StandardCharsets.UTF_8);
                System.out.println("[ESP32] " + payload);
                if (payload.startsWith("BOARDED")) {
                    boarded.set(true);
                    System.out.println("Confirmare urcare primita! Urmarirea a fost oprita.");
                }
            }

            @Override
            public void deliveryComplete(IMqttDeliveryToken token) {}
        });

        mqtt.connect(mqttOpts);
        mqtt.subscribe(evtTopic, 1);

        Map<Integer, VehiclePos> vehicles = new ConcurrentHashMap<>();

        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(rabbitHost);
        factory.setPort(rabbitPort);
        factory.setUsername(rabbitUser);
        factory.setPassword(rabbitPass);

        Connection rabbitConn = factory.newConnection();
        Channel channel = rabbitConn.createChannel();

        channel.exchangeDeclare(EXCHANGE_NAME, "fanout");
        channel.queueDeclare(queueName, true, false, false, null);
        channel.queueBind(queueName, EXCHANGE_NAME, "");

        channel.basicConsume(queueName, true, (tag, delivery) -> {
            try {
                String json = new String(delivery.getBody(), StandardCharsets.UTF_8);
                JSONObject v = new JSONObject(json);
                if (v.optInt("route_id", -1) != chosenRouteId) {
                    return;
                }
                int id = v.optInt("id", -1);
                double lat = v.optDouble("lat", Double.NaN);
                double lon = v.optDouble("lon", Double.NaN);
                if (id < 0 || Double.isNaN(lat) || Double.isNaN(lon)) {
                    return;
                }
                String label = v.isNull("label") ? String.valueOf(id) : v.optString("label", String.valueOf(id));
                String tripId = v.isNull("trip_id") ? "" : v.optString("trip_id", "");
                vehicles.put(id, new VehiclePos(id, label, tripId, lat, lon, System.currentTimeMillis()));
            } catch (Exception ignored) {
            }
        }, tag -> {});

        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduler.scheduleAtFixedRate(() -> {
            if (boarded.get()) return;
            try {
                long now = System.currentTimeMillis();
                VehiclePos closest = null;
                double minDist = Double.MAX_VALUE;

                for (VehiclePos vp : vehicles.values()) {
                    if (now - vp.seenAtMs() > VEHICLE_EXPIRE_MS) continue;
                    if (!vp.tripId().isEmpty() && !chosenTripId.isEmpty() && !vp.tripId().equals(chosenTripId)) {
                        continue;
                    }
                    double d = distanceAlongPolylineMeters(vp.lat(), vp.lon(), routePoints, stopIdx);
                    if (Double.isNaN(d)) continue;
                    if (d < minDist) {
                        minDist = d;
                        closest = vp;
                    }
                }

                String payload;
                if (closest == null) {
                    payload = String.format("BUS;NO_BUS;0;%s;-", lineName);
                } else {
                    int distM = (int) Math.round(minDist);
                    String status = (distM < 500) ? "ARRIVING" : (distM <= 1500 ? "APPROACHING" : "FAR");
                    payload = String.format("BUS;%s;%d;%s;%s", status, distM, lineName, closest.label());
                }

                MqttMessage msg = new MqttMessage(payload.getBytes(StandardCharsets.UTF_8));
                msg.setQos(1);
                mqtt.publish(cmdTopic, msg);
                System.out.println("[MQTT] -> " + payload);
            } catch (Exception e) {
                System.err.println("Publish error: " + e.getMessage());
            }
        }, 2, 5, TimeUnit.SECONDS);

        System.out.println("Apasa ENTER pentru oprire.");
        scanner.nextLine();

        scheduler.shutdownNow();
        if (mqtt.isConnected()) {
            MqttMessage idleMsg = new MqttMessage(("BUS;IDLE;0;" + lineName + ";-").getBytes(StandardCharsets.UTF_8));
            idleMsg.setQos(1);
            mqtt.publish(cmdTopic, idleMsg);
            mqtt.disconnect();
        }
        mqtt.close();
        channel.close();
        rabbitConn.close();
    }

    private static JSONObject getJson(HttpClient http, String url, String apiKey) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .header("X-API-Key", apiKey)
                .GET()
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new RuntimeException("HTTP " + resp.statusCode() + ": " + resp.body());
        }
        return new JSONObject(resp.body());
    }

    private static double haversineMeters(double lat1, double lon1, double lat2, double lon2) {
        double r = 6371000.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        a = Math.min(1.0, Math.max(0.0, a));
        return 2 * r * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    private static double polylineLengthMeters(List<LatLon> points) {
        double total = 0.0;
        for (int i = 0; i < points.size() - 1; i++) {
            LatLon a = points.get(i);
            LatLon b = points.get(i + 1);
            total += haversineMeters(a.lat(), a.lon(), b.lat(), b.lon());
        }
        return total;
    }

    private static double distanceAlongPolylineMeters(
            double busLat, double busLon,
            List<LatLon> polyline, int targetIdx) {

        if (polyline.isEmpty() || targetIdx < 0 || targetIdx >= polyline.size()) {
            return Double.NaN;
        }
        if (polyline.size() == 1 || targetIdx == 0) {
            LatLon target = polyline.get(targetIdx);
            return haversineMeters(busLat, busLon, target.lat(), target.lon());
        }

        final double r = 6371000.0;
        double cosLat = Math.cos(Math.toRadians(busLat));

        int bestSeg = -1;
        double bestPerpSq = Double.MAX_VALUE;
        double bestT = 0.0;

        for (int i = 0; i < polyline.size() - 1; i++) {
            LatLon a = polyline.get(i);
            LatLon b = polyline.get(i + 1);

            double ax = r * Math.toRadians(a.lon() - busLon) * cosLat;
            double ay = r * Math.toRadians(a.lat() - busLat);
            double bx = r * Math.toRadians(b.lon() - busLon) * cosLat;
            double by = r * Math.toRadians(b.lat() - busLat);

            double dx = bx - ax;
            double dy = by - ay;
            double lenSq = dx * dx + dy * dy;

            double t = (lenSq == 0.0) ? 0.0 : -(ax * dx + ay * dy) / lenSq;
            t = Math.min(1.0, Math.max(0.0, t));

            double px = ax + t * dx;
            double py = ay + t * dy;
            double perpSq = px * px + py * py;

            if (perpSq < bestPerpSq) {
                bestPerpSq = perpSq;
                bestSeg = i;
                bestT = t;
            }
        }

        if (bestSeg > targetIdx || (bestSeg == targetIdx && bestT > 0.0)) {
            return Double.NaN;
        }
        if (bestSeg == targetIdx) {
            return 0.0;
        }

        LatLon segStart = polyline.get(bestSeg);
        LatLon segEnd = polyline.get(bestSeg + 1);
        double projLat = segStart.lat() + bestT * (segEnd.lat() - segStart.lat());
        double projLon = segStart.lon() + bestT * (segEnd.lon() - segStart.lon());

        double remaining = haversineMeters(projLat, projLon, segEnd.lat(), segEnd.lon());
        for (int j = bestSeg + 1; j < targetIdx; j++) {
            LatLon p1 = polyline.get(j);
            LatLon p2 = polyline.get(j + 1);
            remaining += haversineMeters(p1.lat(), p1.lon(), p2.lat(), p2.lon());
        }
        return remaining;
    }

    private static String requireEnv(String name) {
        String val = System.getenv(name);
        if (val == null || val.isBlank()) {
            throw new IllegalStateException("Lipseste " + name);
        }
        return val;
    }

    private static String envOrDefault(String name, String def) {
        String val = System.getenv(name);
        return (val == null || val.isBlank()) ? def : val;
    }
}