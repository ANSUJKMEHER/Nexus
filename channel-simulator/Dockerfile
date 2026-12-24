FROM eclipse-temurin:21-jdk-alpine AS build
WORKDIR /workspace
COPY pom.xml .
COPY contracts contracts
COPY channel-simulator channel-simulator
COPY core/pom.xml core/pom.xml
COPY distribution/pom.xml distribution/pom.xml
RUN apk add --no-cache maven && mvn -pl channel-simulator -am -DskipTests package

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
RUN addgroup -S nexus && adduser -S nexus -G nexus
COPY --from=build /workspace/channel-simulator/target/nexus-channel-simulator-*.jar app.jar
USER nexus
EXPOSE 8082
ENTRYPOINT ["java", "-XX:+UseZGC", "-XX:MaxRAMPercentage=75.0", "-jar", "app.jar"]
