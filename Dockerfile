# ==========================================
# STAGE 1: Build (Maven & Java 21 LTS)
# ==========================================
FROM maven:3.10.0-eclipse-temurin-27 AS build
WORKDIR /app

COPY pom.xml .
RUN mvn -B dependency:go-offline

COPY src ./src
RUN mvn -B package -DskipTests
RUN mkdir -p /app/data && touch /app/data/.keep

# ==========================================
# STAGE 2: Run (Distroless & Rootless)
# ==========================================
FROM gcr.io/distroless/java21-debian12:nonroot

LABEL org.opencontainers.image.title="MQ Benchmarker" \
      org.opencontainers.image.description="Lightweight, multi-protocol benchmark tool for MQ Brokers" \
      org.opencontainers.image.vendor="Prospectum-ICT B.V." \
      org.opencontainers.image.source="https://github.com/prospectum-ict/mq-benchmarker"

WORKDIR /app
COPY --chown=65532:65532 --from=build /app/data /app/data
COPY --chown=65532:65532 --from=build /app/target/mq-benchmarker.jar /app/app.jar

# Expliciet numeriek UID voor strikte Podman / Enterprise container-policies
USER 65532:65532

ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75.0"

EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
