# Build the jar first (mvn -B package -DskipTests); the image only packages it,
# so CI and local builds ship the exact jar that was tested.
FROM eclipse-temurin:25-jre-alpine@sha256:69c2a26e9894016e274c880fa542956d005b3755f84db765145185e87405bd89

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
# Inside a container the only local JVM is this one, so list remote targets with --target
# or pass --allow-connect. The access token is printed to the log unless JCONSOLE_WEB_TOKEN is set.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=50", "-jar", "/app/jconsole-web.jar", "--host", "0.0.0.0", "--no-local"]
