# Railway bu dosyayı görürse uygulamayı bununla derler ve çalıştırır.
FROM eclipse-temurin:21-jdk AS build
WORKDIR /app
COPY . .
RUN ./gradlew installDist --no-daemon -x test

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /app/build/install/pt-server /app
# JVM'in konteyner belleğinin %75'ini kullanması; Railway'de bellek limitine göre ayarlanır.
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75"
CMD ["/app/bin/pt-server"]
