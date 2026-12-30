# Shared multi-stage build for the three Spring Boot services.
# docker compose passes MODULE = ingestion-service | categorization-service | query-api
FROM gradle:8.10.2-jdk21 AS build
ARG MODULE
WORKDIR /app
COPY settings.gradle.kts build.gradle.kts ./
COPY common ./common
COPY ingestion-service ./ingestion-service
COPY categorization-service ./categorization-service
COPY query-api ./query-api
RUN gradle :${MODULE}:bootJar --no-daemon -x test

FROM eclipse-temurin:21-jre
ARG MODULE
WORKDIR /app
COPY --from=build /app/${MODULE}/build/libs/*.jar app.jar
ENTRYPOINT ["java", "-jar", "app.jar"]
