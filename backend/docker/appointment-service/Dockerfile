FROM eclipse-temurin:17-jdk-jammy AS build
WORKDIR /workspace
COPY gradlew gradle.properties settings.gradle.kts build.gradle.kts ./
COPY gradle/wrapper/ gradle/wrapper/
COPY backend/core/appointment-service/build.gradle.kts backend/core/appointment-service/
COPY backend/shared/protos/ backend/shared/protos/
COPY backend/core/appointment-service/src/main/ backend/core/appointment-service/src/main/
RUN ./gradlew --no-daemon --max-workers=2 :backend:core:appointment-service:bootJar

FROM eclipse-temurin:17-jre-jammy
RUN apt-get update && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=build /workspace/backend/core/appointment-service/build/libs/appointment-service.jar app.jar
USER 10001:10001
EXPOSE 8080 9090
ENTRYPOINT ["java", "-jar", "app.jar"]
