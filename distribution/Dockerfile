FROM eclipse-temurin:21-jdk-alpine AS build
WORKDIR /workspace
COPY pom.xml .
COPY contracts contracts
COPY distribution distribution
COPY core/pom.xml core/pom.xml
COPY channel-simulator/pom.xml channel-simulator/pom.xml
RUN apk add --no-cache maven && mvn -pl distribution -am -DskipTests package

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
RUN addgroup -S nexus && adduser -S nexus -G nexus
COPY --from=build /workspace/distribution/target/nexus-distribution-*.jar app.jar
USER nexus
EXPOSE 8081
ENTRYPOINT ["java", "-XX:+UseZGC", "-XX:MaxRAMPercentage=75.0", "-jar", "app.jar"]
