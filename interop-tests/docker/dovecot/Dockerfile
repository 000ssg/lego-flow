# Reference IMAP server for the `interop-rest-email` group
# (ImapInteropTest).
#
# There is NO official Dovecot image on Docker Hub: the bare `dovecot`
# repository is a community organization whose pulls are restricted
# (anonymous pull: "repository does not exist or may require docker
# login") — the "Dovecot config compatibility issues with the official
# image" recorded in the disabled-test history. This image builds
# Dovecot from the distro package (debian:trixie ships Dovecot 2.4.x)
# with the 2.x config format the test needs: a single dovecot.conf
# with named passdb/userdb blocks (passwd-file), a test/test identity
# with a maildir, and one seeded message so the interop can SELECT and
# FETCH a real message back.
#
# Built natively per platform (arm64 local, amd64 CI) — no cross-arch
# emulation. The healthcheck lives in docker-compose.rest-email.yml.

FROM debian:trixie-slim

# Keep package postinsts from starting services inside the image.
RUN echo 'exit 101' > /usr/sbin/policy-rc.d

RUN apt-get update && apt-get install -y --no-install-recommends \
        dovecot-core dovecot-imapd \
    && rm -rf /var/lib/apt/lists/* \
    && rm /usr/sbin/policy-rc.d

# Test identity: system user (uid/gid 1000) + maildir, passwd-file
# credentials ({SHA} = base64(sha1("test"))), and one seeded message
# in maildir/new (a plain filename is a valid maildir new/ entry).
#
# passwd-file layout is 7 slots: user:pass:uid:gid:gecos:home:shell
# (src/auth/db-passwd-file.c passwd_file_add). In the USERS file the
# pass slot must be EMPTY and the gecos slot empty — a 6-field
# user:uid:gid:gecos:home:shell line shifts uid/gid and fails with
# "invalid GID 'Test User'". Verified: doveadm user test -> uid/gid/home.
COPY dovecot.conf /etc/dovecot/dovecot.conf
COPY htpasswd /etc/dovecot/htpasswd
COPY users /etc/dovecot/users
COPY seed-message /home/seed-message
RUN set -eux; \
    groupadd -g 1000 test; \
    useradd -u 1000 -g test -m -d /home/test -s /usr/sbin/nologin test; \
    mkdir -p /home/test/mail/cur /home/test/mail/new /home/test/mail/tmp; \
    cp /home/seed-message /home/test/mail/new/000001; \
    rm /home/seed-message; \
    chown -R test:test /home/test; \
    chown dovecot:dovecot /etc/dovecot/htpasswd /etc/dovecot/users; \
    chmod 640 /etc/dovecot/htpasswd /etc/dovecot/users; \
    chmod 644 /etc/dovecot/dovecot.conf

# dovecot -F = foreground (PID 1); log_path = /dev/stdout makes the
# protocol traffic visible in `docker logs`.
CMD ["dovecot", "-F"]
