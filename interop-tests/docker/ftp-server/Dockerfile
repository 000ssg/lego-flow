# vsftpd 3.0.5 — the newest vsftpd both ubuntu:22.04 AND ubuntu:24.04 ship
# (verified: `apt-cache policy vsftpd` → 3.0.5-0ubuntu3.1 on noble; the
# canonical release host vsftpd.beasts.org is dead and no Ubuntu release
# carries an MLSD-capable build). Consequence: MLSD (RFC 3659) is NOT
# advertised by this reference — FtpInteropTest gates the MLSD exercise on
# FEAT (RFC 959 §4.2) and the client adapts to the limited server.
FROM ubuntu:22.04
RUN apt-get update && apt-get install -y vsftpd && rm -rf /var/lib/apt/lists/*
# /run/vsftpd/empty is the compiled-in secure_chroot_dir — the package
# postinst creates it on a live system, but NOT inside the image, so an
# anonymous login dies with "500 OOPS: ... not found: directory given
# in 'secure_chroot_dir'" while the TCP healthcheck still passes.
RUN mkdir -p /srv/ftp/pub /run/vsftpd/empty && chmod a+w /srv/ftp/pub

# Configure vsftpd - use printf to write the config file
RUN printf '%s\n' \
  '# Basic settings' \
  'listen=YES' \
  # Explicit all-interfaces bind. Without listen_address vsftpd also
  # binds 0.0.0.0, but the in-container healthcheck probes 127.0.0.1:21
  # (loopback) and would PASS even for a loopback-only listener, while
  # the published leg (host 2121 -> container eth0:21) is refused — the
  # shape of the 4th/5th FTP CI failures (140001071652, 140286872360):
  # in-container probe healthy, FTP unreachable from outside the
  # container. Pin 0.0.0.0 where it matters so the config cannot drift
  # to a 127.0.0.1 bind the healthcheck cannot see.
  'listen_address=0.0.0.0' \
  'anonymous_enable=YES' \
  'local_enable=YES' \
  'write_enable=YES' \
  'anon_upload_enable=YES' \
  'anon_mkdir_write_enable=YES' \
  'anon_other_write_enable=YES' \
  '' \
  '# Passive mode' \
  'pasv_enable=YES' \
  'pasv_min_port=30000' \
  'pasv_max_port=30009' \
  'pasv_addr_resolve=NO' \
  'pasv_address=127.0.0.1' \
  '' \
  '# Security' \
  'anon_root=/srv/ftp' \
  'connect_from_port_20=NO' \
  'file_open_mode=0666' \
  # vsftpd's compiled-in anon_umask is 077 (tunables.c), applied to every
  # anonymous session (postlogin.c) — uploaded files land 0600, and an
  # anonymous RETR of them fails with 550 "Failed to open file". 0000
  # makes STOR produce 0666 files, readable by the session.
  'anon_umask=0000' \
  '' \
  '# Logging' \
  'xferlog_enable=YES' \
  'xferlog_file=/var/log/vsftpd.log' \
  'xferlog_std_format=NO' \
  '' \
  '# Performance' \
  'max_clients=50' \
  'max_per_ip=10' \
  > /etc/vsftpd.conf

EXPOSE 21 30000-30009
# `0<&2`: vsftpd writes fatal config errors ("500 OOPS: ...") to fd 0 —
# with Docker's default stdin (/dev/null) they were silently swallowed
# (CI 138384964604: the `anon_mkdir_write` typo killed vsftpd at startup
# and the container sat unhealthy for the whole 180 s health budget with
# an EMPTY log). Pointing fd 0 at the stderr target makes the message
# land in `docker logs`, and the crash now EXITS the container instead of
# being masked by a keep-alive `tail -f` (a masked crash reads as a
# health-timeout; an exited container fails the wait loop immediately).
ENTRYPOINT ["/bin/sh", "-c"]
CMD ["exec /usr/sbin/vsftpd /etc/vsftpd.conf 0<&2"]
