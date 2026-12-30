FROM alpine:3.20
RUN apk add --no-cache rsyslog netcat-openbsd
RUN mkdir -p /etc/rsyslog.d && \
    printf 'module(load="imudp")\ninput(type="imudp" port="514")\n' > /etc/rsyslog.d/udp.conf
EXPOSE 514/udp
ENTRYPOINT ["rsyslogd", "-n", "-f", "/etc/rsyslog.conf"]
