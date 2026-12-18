/**
 * MQTT protocol implementation (v3.1.1 / v5.0) for IoT pub/sub messaging.
 *
 * <p>Provides a composable MQTT stack including protocol codec, topic matching
 * with wildcard support, client with QoS message flows (connection loss fires
 * {@link ssg.legoflow.messaging.mqtt.client.MqttCallback#onConnectionLost(Throwable)};
 * reconnection is caller-driven, not automatic), and a lightweight message
 * broker with session persistence and retained messages.
 *
 * @since 0.1.0
 */
package ssg.legoflow.messaging.mqtt;
