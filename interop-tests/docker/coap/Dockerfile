FROM alpine:3.20
RUN apk add --no-cache openjdk21 maven
WORKDIR /coap
COPY pom.xml .
COPY src ./src
RUN mvn -q -DskipTests package && mkdir -p /app/lib && cp target/coap-server-1.0.jar /app/ && cp target/lib/*.jar /app/lib/
COPY src/main/resources/littleproxy.cfg /app/server.cfg
EXPOSE 5683/udp
ENTRYPOINT ["java", "-cp", "/app/lib/*:/app/coap-server-1.0.jar", "example.CoapInteropServer"]
