# Build and test with the full JDK, then run on a small JRE image.
FROM eclipse-temurin:21-jdk AS build
WORKDIR /app
COPY src ./src
RUN javac --release 21 -d out $(find src -name '*.java') \
 && cp -r src/main/resources/static out/static \
 && java -cp out dev.haytame.seatwise.SeatwiseTests

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /app/out ./out
RUN useradd --system --no-create-home seatwise
USER seatwise
ENV HOST=0.0.0.0 PORT=8080 STATIC_DIR=/app/out/static
EXPOSE 8080
CMD ["java", "-XX:MaxRAMPercentage=70", "-cp", "out", "dev.haytame.seatwise.Main"]
