
# Stage 1: Build application
FROM gradle:8-jdk21 AS build

WORKDIR /app

COPY . .

RUN chmod +x gradlew
RUN ./gradlew clean bootJar --no-daemon

# Stage 2: Run application
FROM eclipse-temurin:21-jre

WORKDIR /app

COPY --from=build /app/build/libs/ /app/build/

RUN find /app/build -name "*.jar" ! -name "*-plain.jar" -exec cp {} /app/app.jar \;

EXPOSE 10000

ENTRYPOINT ["sh", "-c", "java -Dserver.port=${PORT:-10000} -jar app.jar"]
