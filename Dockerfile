FROM maven:3.9.9-eclipse-temurin-17 AS build
WORKDIR /workspace

COPY pom.xml .
COPY src ./src
COPY allowed.json ./allowed.json
RUN mvn -B -ntp -Pbff package

FROM eclipse-temurin:17-jre-jammy
WORKDIR /app

COPY --from=build /workspace/target/java-reverse-proxy-bff.jar /app/app.jar
COPY allowed.json /app/allowed.json

ENV PORT=8080 \
    PROXY_LISTEN_SCHEME=http \
    PROXY_LISTEN_HOST=0.0.0.0 \
    BFF_ALLOWED_FILE=/app/allowed.json \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=65.0"

EXPOSE 8080
USER 10001:10001
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
