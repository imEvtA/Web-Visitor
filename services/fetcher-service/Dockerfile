FROM eclipse-temurin:25-jdk AS builder
WORKDIR /workspace

COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle ./gradle
COPY libs ./libs
COPY services/fetcher-service ./services/fetcher-service

RUN ./gradlew :services:fetcher-service:bootJar --no-daemon

FROM eclipse-temurin:25-jre-alpine
WORKDIR /app

RUN addgroup -S app && adduser -S app -G app
COPY --from=builder /workspace/services/fetcher-service/build/libs/app.jar app.jar
RUN chown app:app app.jar

USER app:app
EXPOSE 8082
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75.0"

ENTRYPOINT ["sh", "-c", "java $JAVA_OPTS -jar /app/app.jar"]
