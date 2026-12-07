FROM eclipse-temurin:21-jre
WORKDIR /app
COPY target/trade-reconciliation-engine.jar app.jar
COPY config.yaml .
ENTRYPOINT ["java", "-jar", "app.jar"]
