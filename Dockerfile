FROM node:22-alpine AS ui
WORKDIR /build/ui
COPY admin-ui/package*.json ./
RUN npm ci --no-audit --no-fund
COPY admin-ui/index.html admin-ui/vite.config.js ./
COPY admin-ui/src/ src/
COPY admin-ui/tests/ tests/
RUN npm test && npm run build

FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /build
COPY pom.xml ./
COPY src/ src/
COPY --from=ui /build/ui/dist/ src/main/resources/static/
RUN mvn -B -ntp package

FROM eclipse-temurin:17-jre-jammy
RUN apt-get update && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 review && useradd --uid 10001 --gid 10001 --create-home review \
    && install -d -m 0700 -o review -g review /data
WORKDIR /app
COPY --from=build /build/target/pr-review-agent-*.jar /app/app.jar
ENV APP_DATA_DIR=/data
USER 10001:10001
VOLUME ["/data"]
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=5s --start-period=45s --retries=3 \
    CMD ["curl","--fail","--silent","--max-time","4","--output","/dev/null","http://127.0.0.1:8080/health"]
ENTRYPOINT ["java","-jar","/app/app.jar"]
