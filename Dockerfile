# ==========================================
# STAGE 1: Build (Maven & Java 25 LTS)
# ==========================================
FROM maven:3.9-eclipse-temurin-25 AS build
WORKDIR /app

COPY pom.xml .
RUN mvn -B dependency:go-offline

COPY src ./src
RUN mvn -B package -DskipTests
RUN mkdir -p /data && touch /data/.keep

# ==========================================
# STAGE 2: Run (Distroless Java 25 & Rootless)
# ==========================================
FROM gcr.io/distroless/java25-debian13:nonroot

LABEL org.opencontainers.image.title="MQ Benchmarker" \
      org.opencontainers.image.description="Lightweight, multi-protocol benchmark tool for MQ Brokers" \
      org.opencontainers.image.vendor="Prospectum-ICT B.V." \
      org.opencontainers.image.source="https://github.com/prospectum-ict/mq-benchmarker"

WORKDIR /app
COPY --chown=65532:65532 --from=build /data /data
COPY --chown=65532:65532 --from=build /app/target/mq-benchmarker.jar /app/app.jar

# Explicit numeric UID/GID for strict rootless Podman and enterprise container policies
USER 65532:65532

ENV CONFIG_DIR="/data" \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75.0"

VOLUME ["/data"]
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
