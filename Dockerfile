# crmservice image. CI builds build/libs/app.jar first (./gradlew bootJar), then runs docker build.
FROM eclipse-temurin:21-jre

RUN useradd --system --uid 10001 --no-create-home crm
# Profile photos and logs live here (the file_vault volume); a new named volume takes this folder's owner
RUN mkdir -p /var/lib/crm/file-vault /logs/crmservice && chown -R crm /var/lib/crm/file-vault /logs/crmservice
WORKDIR /app
COPY build/libs/app.jar app.jar

USER crm
EXPOSE 8100

# Secrets come from the environment (the server's .env file), never from the image
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
