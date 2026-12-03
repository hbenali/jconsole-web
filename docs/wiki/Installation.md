# Installation

jconsole-web is one jar with no dependencies. It needs Java 17 or newer (a **JDK** if you want to attach to local JVMs).

## Jar

Download `jconsole-web-X.Y.jar` from the [releases](https://github.com/hbenali/jconsole-web/releases), then:

```sh
java -jar jconsole-web-X.Y.jar
```

A token is generated and printed; open the printed URL. Use `--help` for all options.

## Docker

```sh
docker run --rm -p 8080:8080 -e JCONSOLE_WEB_TOKEN=change-me-please hbenali/jconsoleweb \
  --target 'app=service:jmx:rmi:///jndi/rmi://host:9010/jmxrmi'
```

The same image is on GHCR as `ghcr.io/hbenali/jconsoleweb`. Images run as a non-root user and are built for amd64 and arm64
with SBOM and provenance attestations. Inside a container there are no other local JVMs, so list remote ones with `--target`.

### Docker with https

Mount the certificate and key read-only and point the TLS options at them (the container runs as uid 10001, which must be
able to read the key: `chown 10001 key.pem && chmod 600 key.pem`, or a secret mount with that owner):

```sh
docker run --rm -p 8443:8080 -e JCONSOLE_WEB_TOKEN_FILE=/run/secrets/token \
  -v /etc/jcw/token:/run/secrets/token:ro \
  -v /etc/jcw/tls:/tls:ro -e JCONSOLE_WEB_TLS_CERT=/tls/fullchain.pem -e JCONSOLE_WEB_TLS_KEY=/tls/key.pem \
  hbenali/jconsoleweb --target 'app=service:jmx:rmi:///jndi/rmi://host:9010/jmxrmi'
```

Then open `https://your-host:8443/`. The image's `HEALTHCHECK` tries `http://127.0.0.1:8080/healthz` and then
`https://127.0.0.1:8080/healthz` (busybox `wget --no-check-certificate`: the certificate names your host, not
127.0.0.1, and this is only a loopback liveness probe), so it works with
TLS on or off; with `-p`/`--port` other than 8080 override it (`--health-cmd`). Restart the container after renewing the
certificate.

## From source

```sh
git clone https://github.com/hbenali/jconsole-web && cd jconsole-web
mvn -B package -DskipTests
java -jar target/jconsole-web-*.jar
```

## Upgrading

Replace the jar (or pull the new image tag) and restart. Users files and options are read at startup; there is no database.

## JVM flags in Docker

Set `JCONSOLE_WEB_JAVA_OPTS` (space separated, no globbing). It replaces the default
`-XX:MaxRAMPercentage=50 -XX:+ExitOnOutOfMemoryError`:

```sh
docker run --rm -p 8080:8080 -e JCONSOLE_WEB_TOKEN=change-me-please \
  -e JCONSOLE_WEB_JAVA_OPTS='-Xmx512m -XX:+UseSerialGC' hbenali/jconsoleweb
```
