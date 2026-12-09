FROM gradle:8.14.3-jdk21 AS build
WORKDIR /src
COPY . .
RUN gradle installDist --no-daemon -q

FROM eclipse-temurin:21-jre
COPY --from=build /src/build/install/inferencelab-gateway /opt/gateway
EXPOSE 9000
ENTRYPOINT ["/opt/gateway/bin/inferencelab-gateway"]
