# cdb's server in a minimal image: the jar built from this checkout, run by a Java runtime trimmed to the modules the
# jar needs, on a distroless base (no shell, no package manager) as user 65532.
# Every release publishes it as ghcr.io/marregui/cdb:<version>.
#   docker build -t cdb .
#   mkdir -p cdb-data
#   docker run -d --stop-timeout 70 --user "$(id -u):$(id -g)" -p 127.0.0.1:9000:9000 -p 127.0.0.1:8812:8812 \
#     -v "$PWD/cdb-data:/data" cdb
# The data lives in /data/db and the two secrets in /data/auth (cdb writes them on its first start; every client
# presents one). A PKCS12 keystore at /data/tls/keystore.p12, its password in /data/tls/keystore.password, turns TLS
# on for both ports (docs/cdb.md section 4.1). Arguments after the image name are added to the server's options
# (docs/cdb.md section 2.2), such as --query-threads 4.

# Temurin 25 JDK (Ubuntu), the multi-platform index digest
FROM eclipse-temurin:25-jdk@sha256:a3004be8af9de358fb952d3535a3c3475d16d32430b9dff29f91a6fb8f9c8677 AS build
ARG VERSION=0.0.0-SNAPSHOT
WORKDIR /src
COPY . .
RUN --mount=type=cache,target=/root/.gradle \
    ./gradlew --no-daemon --quiet shadowJar -Pversion="$VERSION" \
    && cp "build/libs/cdb-$VERSION.jar" /cdb.jar
# the runtime holds the modules jdeps finds named by the jar's classes, its bundled libraries' included
RUN jlink --strip-debug --no-man-pages --no-header-files --compress=zip-9 --output /jre \
      --add-modules "$(jdeps --ignore-missing-deps --multi-release 25 --print-module-deps /cdb.jar)" \
    && mkdir -p /data/db /data/auth /data/tls

# glibc, CA certificates and tzdata, user nonroot (65532); the multi-platform index digest
FROM gcr.io/distroless/base-debian12:nonroot@sha256:7f0c72cd138b442ae0deeb69c08b1acf5525439ba251a49ad93c320a061567e5
# the first ties the published image to its repository
LABEL org.opencontainers.image.source="https://github.com/marregui/cdb" \
      org.opencontainers.image.description="cdb, a columnar SQL database for measurements and events" \
      org.opencontainers.image.licenses="Apache-2.0"
COPY --from=build /jre /jre
COPY --from=build /cdb.jar /cdb.jar
COPY --from=build --chown=65532:65532 /data /data
USER 65532:65532
VOLUME /data
EXPOSE 9000 8812
ENTRYPOINT ["/jre/bin/java", "--enable-native-access=ALL-UNNAMED", "-cp", "/cdb.jar", "dev.marregui.cdb.CdbServe", \
    "/data/db", "9000", "--pg-port", "8812", "--bind", "0.0.0.0", "--auth-dir", "/data/auth", \
    "--tls-dir", "/data/tls"]
CMD []
