FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
COPY src/main src/main
COPY web web
RUN --mount=type=cache,target=/root/.m2 mvn -q -DskipTests package

# The docker command is used only by the control service.
FROM docker:29-cli AS docker

FROM eclipse-temurin:21-jre
COPY --from=docker /usr/local/bin/docker /usr/local/bin/docker
COPY --from=build /build/target/dynamo.jar /app/dynamo.jar
# Small heaps, so that eight nodes and the monitoring fit in Docker Desktop's default memory.
ENV JAVA_TOOL_OPTIONS="-Xmx256m -XX:+UseSerialGC -XX:+ExitOnOutOfMemoryError"
CMD ["java", "-cp", "/app/dynamo.jar", "dynamo.node.NodeMain"]
