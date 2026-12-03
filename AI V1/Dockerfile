FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
COPY src src
RUN mvn -B package
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /build/target/dynamo-1.0.0.jar /app/dynamo.jar
ADD https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/download/v2.12.0/opentelemetry-javaagent.jar /app/otel.jar
ENTRYPOINT ["java","-javaagent:/app/otel.jar","-jar","/app/dynamo.jar"]
