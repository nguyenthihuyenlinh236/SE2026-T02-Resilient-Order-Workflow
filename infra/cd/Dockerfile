FROM eclipse-temurin:17-jre-alpine
COPY --chown=10001:10001 --chmod=0444 app.jar /app.jar
USER 10001:10001
ENTRYPOINT ["java", "-jar", "/app.jar"]
