# syntax=docker/dockerfile:1
# Lumaframe Server – multi-stage build: web (Node) → server (JDK) → trimmed JRE → runtime.
# Base images are pinned by digest and updated deliberately. Multi-platform (linux/amd64, linux/arm64): the web and
# the server are built once on the build machine, only the JRE and the runtime are per platform.

FROM --platform=$BUILDPLATFORM node:22-bookworm-slim@sha256:e9f565d32859f0cbfb52125eafe8be39390f24dac302dc3cdf566e8ba3ab21ee AS web
WORKDIR /src/web
COPY web/package.json web/package-lock.json ./
RUN --mount=type=cache,target=/root/.npm npm ci --no-audit --no-fund --loglevel=error
COPY web/ ./
RUN LUMAFRAME_WEB_OUT=/web npm run build -- --logLevel warn

FROM --platform=$BUILDPLATFORM eclipse-temurin:21-jdk@sha256:db5cc6341a1d7bc40cdb51e1f0d9824f3bb2cc8107d29da421dc4df7d11f05f1 AS build
ARG VERSION=0.1.0-dev
WORKDIR /src
COPY . .
COPY --from=web /web /web
# Tests run in CI; here only the distribution with the bundled web is built.
RUN --mount=type=cache,target=/root/.gradle \
    ./gradlew --no-daemon --console=plain -PlumaframeVersion="$VERSION" -Plumaframe.webDist=/web :server-app:installDist \
 && cp -r server-app/build/install/lumaframe-server /dist

FROM eclipse-temurin:21-jdk@sha256:db5cc6341a1d7bc40cdb51e1f0d9824f3bb2cc8107d29da421dc4df7d11f05f1 AS jre
# Custom trimmed JRE: modules from jdeps + modules loaded only at run time (jdeps does not detect them):
# jdk.crypto.ec (Ed25519 identity), jdk.localedata (locale-aware sorting), jdk.charsets (windows-1250 in old tags),
# java.net.http (HTTP client for add-ons).
RUN jlink --add-modules java.base,java.desktop,java.instrument,java.management,java.naming,java.net.http,java.sql,java.xml,jdk.jfr,jdk.unsupported,jdk.crypto.ec,jdk.localedata,jdk.charsets,jdk.naming.dns \
          --include-locales=en,cs --strip-debug --no-man-pages --no-header-files --compress=zip-6 --output /jre

FROM debian:bookworm-slim@sha256:734a72b3d6142a71993b4bc580ca01d8ca687f77a2c422d96a961d3376b179bc
LABEL org.opencontainers.image.title="Lumaframe Server" \
      org.opencontainers.image.licenses="AGPL-3.0-or-later" \
      org.opencontainers.image.source="https://github.com/klucon/lumaframe-server"
# FFmpeg: jellyfin-ffmpeg – a standalone package from the Jellyfin repository; Jellyfin itself is not installed.
# It contains ffprobe (technical analysis) and ffmpeg with hardware acceleration and tone mapping.
# The version is pinned so it does not change between builds by itself.
ARG JELLYFIN_FFMPEG_VERSION=7.1.4-3-bookworm
# The fingerprint of the repository signing key is pinned: a spoofed key stops the build.
ARG JELLYFIN_KEY_FINGERPRINT=4918AABC486CA052358D778D49023CD01DE21A7B
# PostgreSQL client (pg_dump for the backup before a database migration) from the PostgreSQL repository: the same major
# version as the database in the sample compose.yaml; a newer pg_dump can also back up older servers.
ARG POSTGRESQL_CLIENT=postgresql-client-18
ARG POSTGRESQL_KEY_FINGERPRINT=B97B0AFCAA1A47F044F244A07FCC7D46ACCC4CF8
RUN apt-get update \
 && apt-get install -y --no-install-recommends ca-certificates curl gnupg tzdata \
 && curl -fsSL https://repo.jellyfin.org/jellyfin_team.gpg.key -o /tmp/jellyfin.key \
 && test "$(gpg --show-keys --with-colons /tmp/jellyfin.key | awk -F: '/^fpr/{print $10; exit}')" = "$JELLYFIN_KEY_FINGERPRINT" \
 && gpg --dearmor -o /usr/share/keyrings/jellyfin.gpg /tmp/jellyfin.key && rm /tmp/jellyfin.key \
 && echo "deb [signed-by=/usr/share/keyrings/jellyfin.gpg] https://repo.jellyfin.org/debian bookworm main" > /etc/apt/sources.list.d/jellyfin.list \
 && curl -fsSL https://www.postgresql.org/media/keys/ACCC4CF8.asc -o /tmp/postgresql.key \
 && test "$(gpg --show-keys --with-colons /tmp/postgresql.key | awk -F: '/^fpr/{print $10; exit}')" = "$POSTGRESQL_KEY_FINGERPRINT" \
 && gpg --dearmor -o /usr/share/keyrings/postgresql.gpg /tmp/postgresql.key && rm /tmp/postgresql.key \
 && echo "deb [signed-by=/usr/share/keyrings/postgresql.gpg] https://apt.postgresql.org/pub/repos/apt bookworm-pgdg main" > /etc/apt/sources.list.d/postgresql.list \
 && apt-get update \
 && apt-get install -y --no-install-recommends "jellyfin-ffmpeg7=${JELLYFIN_FFMPEG_VERSION}" "$POSTGRESQL_CLIENT" \
 && apt-get purge -y gnupg && apt-get autoremove -y \
 && rm -rf /var/lib/apt/lists/* \
 && mkdir -p /config /cache && chown 1000:1000 /config /cache
COPY --from=jre /jre /opt/java
COPY --from=build /dist /opt/lumaframe-server
# The add-on runner runs on the host; it is shipped with the image so it always matches the server version:
# docker compose cp lumaframe-server:/opt/lumaframe-server/addon-runner/runner.py ~/lumaframe/addon-runner.py
COPY tools/addons/runner.py /opt/lumaframe-server/addon-runner/runner.py
ENV JAVA_HOME=/opt/java \
    PATH=/opt/java/bin:$PATH \
    LANG=C.UTF-8
# JVM: G1 with periodic GC returns memory to the system when idle
# (measured with tools/perf.py: 691 → 321 MB RSS after load; SerialGC did not).
ENV LUMAFRAME_CONFIG_DIR=/config \
    LUMAFRAME_CACHE_DIR=/cache \
    LUMAFRAME_PORT=8095 \
    LUMAFRAME_FFPROBE=/usr/lib/jellyfin-ffmpeg/ffprobe \
    LUMAFRAME_FFMPEG=/usr/lib/jellyfin-ffmpeg/ffmpeg \
    JAVA_OPTS="-XX:MaxRAMPercentage=50 -XX:+UseG1GC -XX:G1PeriodicGCInterval=15000 -XX:MaxHeapFreeRatio=30 -XX:MinHeapFreeRatio=10"
VOLUME ["/config", "/cache"]
EXPOSE 8095
# Unprivileged user; can be changed in compose with user: "PUID:PGID".
USER 1000:1000
HEALTHCHECK --interval=30s --timeout=5s --start-period=30s --retries=3 \
  CMD curl -fsS "http://127.0.0.1:${LUMAFRAME_PORT}/health" || exit 1
ENTRYPOINT ["/opt/lumaframe-server/bin/lumaframe-server"]
