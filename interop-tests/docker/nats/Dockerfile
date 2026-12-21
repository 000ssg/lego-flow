FROM alpine:3.20
RUN apk add --no-cache nats-server netcat-openbsd
EXPOSE 4222
ENTRYPOINT ["nats-server"]
CMD ["--addr", "0.0.0.0", "--port", "4222"]
