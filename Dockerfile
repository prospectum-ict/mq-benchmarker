# ==========================================
# STAGE 1: Build (Temurin 25 LTS Noble + Maven Wrapper)
# ==========================================
FROM eclipse-temurin:25-jdk-ubi10-minimal AS build
WORKDIR /app

COPY --chmod=0755 mvnw ./
COPY .mvn .mvn
COPY pom.xml .
RUN ./mvnw -B -ntp dependency:go-offline

COPY src ./src
ARG SKIP_TESTS=true
RUN ./mvnw -B -ntp package -DskipTests=${SKIP_TESTS} && \
    mkdir -p /data && touch /data/.keep

# ==========================================
# STAGE 2: Run (Distroless Java 25 & Rootless)
# ==========================================
FROM gcr.io/distroless/java25-debian13:nonroot

LABEL org.opencontainers.image.title="MQ Benchmarker" \
      org.opencontainers.image.description="Multi-protocol MQ capacity & HA/failover benchmarker with Stepped Benchmarks, run comparison, XSD XML envelopes, dynamic JMS headers, and a hardened rootless Distroless Web UI." \
      org.opencontainers.image.vendor="Prospectum-ICT B.V." \
      org.opencontainers.image.licenses="Apache-2.0" \
      org.opencontainers.image.source="https://github.com/prospectum-ict/mq-benchmarker"

WORKDIR /app

COPY --chown=65532:65532 --chmod=0750 --from=build /data /data
COPY --chown=0:0 --chmod=0444 --from=build /app/target/mq-benchmarker.jar /app/app.jar
COPY --chown=0:0 --chmod=0444 --from=build /app/target/classes/META-INF/sbom/application.cdx.json /app/sbom.cdx.json

USER 65532:65532

ENV CONFIG_DIR="/data" \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=65.0 -Xss512k -XX:+ExitOnOutOfMemoryError -Djava.io.tmpdir=/tmp"

VOLUME ["/data"]
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
