package ssg.legoflow.demos.bridge;

import ssg.legoflow.coap.client.CoapClient;
import ssg.legoflow.coap.protocol.CoapCode;
import ssg.legoflow.coap.protocol.ContentFormat;
import ssg.legoflow.coap.resource.CoapExchange;
import ssg.legoflow.coap.resource.CoapResource;
import ssg.legoflow.coap.server.CoapServer;
import ssg.legoflow.coap.server.CoapServerConfig;
import ssg.legoflow.messaging.mqtt.broker.MqttBroker;
import ssg.legoflow.messaging.mqtt.broker.MqttBrokerConfig;
import ssg.legoflow.messaging.mqtt.client.MqttClient;
import ssg.legoflow.messaging.mqtt.client.MqttClientConfig;
import ssg.legoflow.messaging.mqtt.protocol.QoS;
import ssg.legoflow.messaging.mqtt.transport.InMemoryMqttTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Demonstrates a multi-protocol composition: an MQTT ↔ CoAP bridge.
 *
 * <p>IoT deployments often mix MQTT-native sensors/actuators with
 * constrained HTTP-like clients: the bridge subscribes to the MQTT topics
 * and exposes the latest values as CoAP resources (read direction), and
 * writes CoAP updates back onto the command topic (write direction).
 *
 * <p><b>Read direction</b> — the sensor publishes {@code 23.5} on
 * {@code sensors/temp} (QoS 1) through the in-house {@link MqttBroker};
 * the bridge's subscription stores it into a CoAP resource; a CoAP client
 * (real loopback UDP) GETs {@code /temperature} and reads the value.
 *
 * <p><b>Write direction</b> — the CoAP client PUTs {@code 24.1} to
 * {@code /temperature}; the bridge publishes it on {@code sensors/command};
 * an actuator client subscribed to {@code sensors/#} receives it.
 *
 * <p>Benefits/drawbacks (see the README): the bridge keeps each protocol
 * native on its side (no protocol translation cost on the media path,
 * MQTT QoS/retained semantics preserved) but adds a second hop and a
 * stateful mapping topic ↔ resource that must be maintained.
 *
 * @since 0.2.0
 */
public final class MqttCoapBridgeDemo {

    private static final Logger LOG = LoggerFactory.getLogger(MqttCoapBridgeDemo.class);

    /** The read direction: sensor -> MQTT -> bridge -> CoAP resource. */
    static final String SENSOR_TOPIC = "sensors/temp";
    /** The write direction: CoAP resource -> bridge -> MQTT command topic. */
    static final String COMMAND_TOPIC = "sensors/command";
    /** Topic filter the bridge and actuator subscribe to. */
    static final String TOPIC_FILTER = "sensors/#";
    /** Positive-path latch budget per the D-38 30 s policy scale. */
    static final long LATCH_BUDGET_SECONDS = 30;

    /**
     * Results from running the full demo.
     *
     * @param coapReadValue          the value the CoAP client read from the bridge resource
     * @param mqttCommandValue       the value the actuator received on the command topic
     * @param readDirectionOk        true if the CoAP read returned the MQTT-published value
     * @param writeDirectionOk       true if the CoAP PUT arrived on the MQTT command topic
     */
    public record Results(
            String coapReadValue,
            String mqttCommandValue,
            boolean readDirectionOk,
            boolean writeDirectionOk
    ) {}

    /**
     * Runs both bridge directions: an in-house MQTT broker + in-memory
     * client pairs, and an in-house CoAP server on an ephemeral loopback
     * UDP port.
     *
     * @return the results
     * @throws Exception if a connect, subscribe, publish, or CoAP call fails
     */
    public static Results runAll() throws Exception {
        var broker = new MqttBroker(MqttBrokerConfig.minimal());
        broker.start();

        var coapServer = new CoapServer(CoapServerConfig.withPort(0));
        var resource = new TemperatureResource();
        coapServer.add(resource);
        coapServer.start();

        try {
            int coapPort = coapServer.getPort();
            var bridgePair = InMemoryMqttTransport.createPair();
            var sensorPair = InMemoryMqttTransport.createPair();
            var actuatorPair = InMemoryMqttTransport.createPair();
            broker.handleConnection(bridgePair[0]);
            broker.handleConnection(sensorPair[0]);
            broker.handleConnection(actuatorPair[0]);

            var firstReading = new CountDownLatch(1);
            var actuatorLatch = new CountDownLatch(1);
            var actuatorValue = new AtomicReference<String>();

            try (var bridgeClient = new MqttClient(MqttClientConfig.defaults()
                    .clientId("bridge").build(), bridgePair[1]);
                 var sensorClient = new MqttClient(MqttClientConfig.defaults()
                    .clientId("sensor").build(), sensorPair[1]);
                 var actuatorClient = new MqttClient(MqttClientConfig.defaults()
                    .clientId("actuator").build(), actuatorPair[1])) {

                bridgeClient.connect().get(LATCH_BUDGET_SECONDS, TimeUnit.SECONDS);
                sensorClient.connect().get(LATCH_BUDGET_SECONDS, TimeUnit.SECONDS);
                actuatorClient.connect().get(LATCH_BUDGET_SECONDS, TimeUnit.SECONDS);

                // Bridge: every sensor reading becomes the CoAP resource value
                bridgeClient.subscribe(TOPIC_FILTER, QoS.AT_LEAST_ONCE,
                        (topic, payload, qos, retain) -> {
                            if (SENSOR_TOPIC.equals(topic)) {
                                resource.setLatest(new String(payload, StandardCharsets.UTF_8));
                                firstReading.countDown();
                            }
                        }).get(LATCH_BUDGET_SECONDS, TimeUnit.SECONDS);

                // Actuator: receives the command published from the CoAP PUT
                actuatorClient.subscribe(TOPIC_FILTER, QoS.AT_LEAST_ONCE,
                        (topic, payload, qos, retain) -> {
                            if (COMMAND_TOPIC.equals(topic)) {
                                actuatorValue.set(new String(payload, StandardCharsets.UTF_8));
                                actuatorLatch.countDown();
                            }
                        }).get(LATCH_BUDGET_SECONDS, TimeUnit.SECONDS);

                // Read direction: the sensor publishes a reading over MQTT
                sensorClient.publish(SENSOR_TOPIC, "23.5".getBytes(StandardCharsets.UTF_8),
                        QoS.AT_LEAST_ONCE, false).get(LATCH_BUDGET_SECONDS, TimeUnit.SECONDS);
                boolean readingDelivered = firstReading.await(LATCH_BUDGET_SECONDS, TimeUnit.SECONDS);

                String coapReadValue = null;
                if (readingDelivered) {
                    try (var coapClient = new CoapClient("127.0.0.1", coapPort)) {
                        var response = coapClient.get("/temperature");
                        coapReadValue = CoapCode.CONTENT.equals(response.code())
                                ? response.getPayloadString()
                                : null;
                    }
                }

                // Write direction: the CoAP PUT becomes a MQTT command publish
                resource.setCommandPublisher(bridgeClient);
                try (var coapClient = new CoapClient("127.0.0.1", coapPort)) {
                    var response = coapClient.put("/temperature",
                            "24.1".getBytes(StandardCharsets.UTF_8),
                            ContentFormat.TEXT_PLAIN.value());
                    LOG.info("CoAP PUT /temperature -> {}", response.code());
                }
                boolean commandDelivered = actuatorLatch.await(LATCH_BUDGET_SECONDS, TimeUnit.SECONDS);

                String mqttCommandValue = commandDelivered ? actuatorValue.get() : null;
                LOG.info("Bridge demo: coapRead={} actuatorReceived={} readOk={} writeOk={}",
                        coapReadValue, mqttCommandValue,
                        "23.5".equals(coapReadValue), "24.1".equals(mqttCommandValue));

                return new Results(
                        coapReadValue,
                        mqttCommandValue,
                        "23.5".equals(coapReadValue),
                        "24.1".equals(mqttCommandValue));
            }
        } finally {
            coapServer.stop();
            broker.stop();
        }
    }

    /**
     * The bridged CoAP resource: holds the latest sensor reading (set from
     * the MQTT subscription) and publishes PUT bodies onto the command topic.
     */
    public static final class TemperatureResource extends CoapResource {

        private volatile String latest = "no-reading";
        private volatile MqttClient commandPublisher;

        TemperatureResource() {
            super("temperature", "/temperature", false);
            getAttributes().contentFormat(ContentFormat.TEXT_PLAIN.value())
                    .title("Bridged Sensor Temperature");
        }

        void setLatest(String value) {
            this.latest = value;
        }

        void setCommandPublisher(MqttClient publisher) {
            this.commandPublisher = publisher;
        }

        @Override
        public void handleGet(CoapExchange exchange) {
            exchange.respond(CoapCode.CONTENT,
                    latest.getBytes(StandardCharsets.UTF_8),
                    ContentFormat.TEXT_PLAIN.value());
        }

        @Override
        public void handlePut(CoapExchange exchange) {
            byte[] payload = exchange.getRequest().payload();
            var publisher = commandPublisher;
            if (payload.length == 0 || publisher == null) {
                exchange.respond(CoapCode.BAD_REQUEST);
                return;
            }
            try {
                // Single-request demo — waiting on the publish here is fine
                publisher.publish(COMMAND_TOPIC, payload, QoS.AT_LEAST_ONCE, false)
                        .get(5, TimeUnit.SECONDS);
                exchange.respond(CoapCode.CHANGED);
            } catch (Exception e) {
                exchange.respond(CoapCode.INTERNAL_SERVER_ERROR);
            }
        }
    }

    /**
     * Runs the demo and prints the results.
     *
     * @param args unused
     * @throws Exception if the demo fails
     */
    public static void main(String[] args) throws Exception {
        var results = runAll();
        System.out.println("MQTT-CoAP Bridge Demo Results");
        System.out.println("  CoAP read (from MQTT publish) : " + results.coapReadValue());
        System.out.println("  MQTT command (from CoAP PUT)  : " + results.mqttCommandValue());
        System.out.println("  read direction ok             : " + results.readDirectionOk());
        System.out.println("  write direction ok            : " + results.writeDirectionOk());
    }
}
