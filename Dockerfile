FROM maven:3.9-eclipse-temurin-21 AS builder
WORKDIR /app
COPY pom.xml .
COPY src ./src
RUN mvn -B test package

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=builder /app/target/jvs-together-websocket-1.0.0.jar app.jar
EXPOSE 9001
ENV SERVER_PORT=9001
ENTRYPOINT ["java", "-jar", "app.jar"]
