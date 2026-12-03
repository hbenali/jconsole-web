# Build the jar first (mvn -B package -DskipTests); the image only packages it,
# so CI and local builds ship the exact jar that was tested.
FROM azul/zulu-openjdk-alpine:25-jre-latest@sha256:e0142fa62fb99d67f84e89be2fe671805389559949cfaba0c78ef4c00e5d6655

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

RUN addgroup -S -g 10001 jcw && adduser -S -u 10001 -G jcw -H -s /sbin/nologin jcw
COPY target/jconsole-web-*.jar /app/jconsole-web.jar

USER 10001:10001
EXPOSE 8080
# /healthz answers "ok" without sign-in (and nothing else). Adjust the port if you pass -p.
# Plain http first; with --tls-cert/--tls-key the same port speaks https only, so fall back to that. The certificate
# is not checked there (it names the public host, not 127.0.0.1): a loopback liveness probe, not a trust decision.
HEALTHCHECK --interval=30s --timeout=5s --start-period=20s --retries=3 \
  CMD wget -q -O /dev/null http://127.0.0.1:8080/healthz \
   || wget -q --no-check-certificate -O /dev/null https://127.0.0.1:8080/healthz || exit 1
# Inside a container the only local JVM is this one, so list remote targets with --target
# or pass --allow-connect. The access token is printed to the log unless JCONSOLE_WEB_TOKEN is set.
# JVM flags come from JCONSOLE_WEB_JAVA_OPTS (heap, GC, -D properties...). Split on spaces, no globbing.
# JAVA_TOOL_OPTIONS also works (read by the JVM itself) but prints a "Picked up" line at start.
ENV JCONSOLE_WEB_JAVA_OPTS="-XX:MaxRAMPercentage=50 -XX:+ExitOnOutOfMemoryError"
ENTRYPOINT ["/bin/sh", "-c", "set -f; exec java $JCONSOLE_WEB_JAVA_OPTS -jar /app/jconsole-web.jar --host 0.0.0.0 --no-local \"$@\"", "jconsole-web"]
