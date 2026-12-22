# Hiki server container (docs/deploy.md "Quick start", paths A and B). Built from the extracted release archive
# (hiki-server-<version>-linux-x64/): it copies the prebuilt binary and web app, nothing is compiled or downloaded
# besides the base image and Debian's ca-certificates package. The published image (ghcr.io/tear4pixelation/hiki-server,
# deploy/publish-image.sh) is this Dockerfile too. Works with docker and podman:
#
#   docker compose run --rm hiki set-url https://hiki.example.com   # once: the URL is stored in ./data
#   docker compose up -d
#   docker compose logs hiki                                        # the one-time setup link
#
# debian:stable-slim: the binary links glibc, libcrypt.so.1, libresolv, libm, libgcc_s and libz.so.1, all in the base
# image (distroless "cc" lacks libcrypt.so.1). libcurl, OpenSSL and nghttp2 are inside the binary (Ktor's Curl engine,
# the OAuth client metadata fetch); that fetch checks certificates against ca-certificates' bundle, the one addition.
FROM docker.io/library/debian:stable-slim

RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates \
    && rm -rf /var/lib/apt/lists/*

COPY hiki-server /opt/hiki/hiki-server
COPY web /opt/hiki/web
# The licenses of what the binary and the web app bundle (also in the release archive).
COPY THIRD-PARTY-NOTICES.txt /opt/hiki/THIRD-PARTY-NOTICES.txt

# Inside the container the server listens on all interfaces; compose.yaml publishes it on the host's loopback only.
# Connections then arrive from the container network's gateway (docker's bridge, podman's), so X-Forwarded-For is
# believed from private and loopback networks: only the reverse proxy on the host can reach the published port.
ENV HIKI_DATA_DIR=/data \
    HIKI_HOST=0.0.0.0 \
    HIKI_PORT=8090 \
    HIKI_TRUSTED_PROXIES=127.0.0.0/8,::1,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,169.254.0.0/16,fc00::/7

# Not root; the data directory (a volume) must belong to this user: chown 10001:10001 data on the host.
USER 10001:10001
VOLUME /data
EXPOSE 8090

# The binary asks itself (no curl in the image); it reads the URL from /data to send the right Host.
HEALTHCHECK --interval=30s --timeout=10s --start-period=15s --retries=3 CMD ["/opt/hiki/hiki-server", "healthcheck"]

ENTRYPOINT ["/opt/hiki/hiki-server"]
