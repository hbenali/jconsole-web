# Build the jar first (mvn -B package -DskipTests); the image only packages it,
# so CI and local builds ship the exact jar that was tested.
FROM azul/zulu-openjdk-alpine:25-jre-latest@sha256:1ab53946e2808c9f4e9cafba116ee54e99f5032e7cf8897d17297b2ff43eed94

ARG VERSION=0.0.0-dev
ARG REVISION=""

LABEL org.opencontainers.image.title="jconsole-web" \
      org.opencontainers.image.description="JConsole in your browser: monitor and manage JVMs over JMX from a web UI" \
      org.opencontainers.image.source="https://github.com/hbenali/jconsole-web" \
      org.opencontainers.image.url="https://github.com/hbenali/jconsole-web" \
      org.opencontainers.image.documentation="https://github.com/hbenali/jconsole-web#readme" \
      org.opencontainers.image.licenses="MIT" \
      org.opencontainers.image.authors="Houssem Ben Ali <hbenali.tn@gmail.com>" \
      org.opencontainers.image.version="${VERSION}" \
      org.opencontainers.image.revision="${REVISION}"

# Pick up the fixed OpenSSL (CVE-2026-124709, fixed in 3.5.9-r2) that the pinned base image does not have yet.
# Remove this line once the base image digest includes it (Trivy in CI will say).
RUN apk upgrade --no-cache libcrypto3 libssl3 \
 && addgroup -S -g 10001 jcw && adduser -S -u 10001 -G jcw -H -s /sbin/nologin jcw
COPY target/jconsole-web-*.jar /app/jconsole-web.jar

USER 10001:10001
EXPOSE 8080
# Inside a container the only local JVM is this one, so list remote targets with --target
# or pass --allow-connect. The access token is printed to the log unless JCONSOLE_WEB_TOKEN is set.
# JVM flags come from JCONSOLE_WEB_JAVA_OPTS (heap, GC, -D properties...). Split on spaces, no globbing.
# JAVA_TOOL_OPTIONS also works (read by the JVM itself) but prints a "Picked up" line at start.
ENV JCONSOLE_WEB_JAVA_OPTS="-XX:MaxRAMPercentage=50 -XX:+ExitOnOutOfMemoryError"
ENTRYPOINT ["/bin/sh", "-c", "set -f; exec java $JCONSOLE_WEB_JAVA_OPTS -jar /app/jconsole-web.jar --host 0.0.0.0 --no-local \"$@\"", "jconsole-web"]
