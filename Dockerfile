# Multi-stage build for combined backend (Spring Boot) and frontend (Vue/Vite)

ARG VERSION=dev

##### Backend build stage #####
FROM maven:3.9-eclipse-temurin-21 AS backend-builder

ARG VERSION
WORKDIR /build

# Copy root POM and backend module into build context
COPY pom.xml /build/pom.xml
COPY backend /build/backend

# Why: keep the original module layout so relativePath (../pom.xml) resolves correctly
# Install parent POM to local repository (no modules)
RUN mvn -N -f pom.xml install

# Build backend module (skip tests)
WORKDIR /build/backend
RUN mvn clean package -DskipTests


##### Frontend build stage #####
FROM node:22-alpine AS frontend-builder

ARG VERSION
ENV VITE_APP_VERSION=${VERSION}

# Why: keep frontend/ and docs/ as siblings so the in-app help can import
# docs/manual at build time with the same relative path used in local dev.
WORKDIR /build/frontend

# Copy root-level package.json / lockfile for frontend (the Docker build context is repo root)
COPY frontend/package.json frontend/yarn.lock ./

# Install dependencies
RUN yarn install

# Copy frontend source code
COPY frontend/ ./

# Copy the manual so the help center can render the same Markdown as GitHub
COPY docs/manual/ /build/docs/manual/

# Build production assets
RUN yarn build-only


##### Final runtime image (backend + nginx) #####
FROM eclipse-temurin:21-jre-alpine

ARG VERSION
WORKDIR /app

# Install nginx and busybox-extras (for nc in healthcheck)
RUN apk add --no-cache nginx busybox-extras

# Why: backend artifacts are generated under the backend module target directory
COPY --from=backend-builder /build/backend/target/*.jar /app/app.jar

# Copy frontend static files into nginx html root
COPY --from=frontend-builder /build/frontend/dist /usr/share/nginx/html

# Copy nginx configuration from frontend module
COPY frontend/nginx.conf /etc/nginx/http.d/default.conf

# Create backend-related directories
RUN mkdir -p /app/logs /app/drivers /app/config /app/job

# Provide lightweight CLI wrappers for emergency password recovery and offline secret rotation
RUN printf '#!/bin/sh\nexec java -Dspring.config.additional-location=optional:file:/app/config/application.properties -Dloader.main=com.wgzhao.addax.admin.AdminApplication -cp /app/app.jar org.springframework.boot.loader.launch.PropertiesLauncher --reset-password "$@"\n' \
  > /usr/local/bin/addax-reset-password && chmod +x /usr/local/bin/addax-reset-password \
  && printf '#!/bin/sh\nexec java -Dspring.config.additional-location=optional:file:/app/config/application.properties -Dloader.main=com.wgzhao.addax.admin.AdminApplication -cp /app/app.jar org.springframework.boot.loader.launch.PropertiesLauncher --rotate-secrets "$@"\n' \
  > /usr/local/bin/addax-rotate-secrets && chmod +x /usr/local/bin/addax-rotate-secrets

# Expose backend and frontend ports
EXPOSE 50601 80

# Simple healthcheck: check backend port and nginx HTTP
# Why: 127.0.0.1 rather than localhost — nginx listens on IPv4 only, and busybox wget prefers ::1.
HEALTHCHECK --interval=30s --timeout=10s --start-period=60s --retries=3 \
  CMD nc -z 127.0.0.1 50601 && wget --quiet --tries=1 --spider http://127.0.0.1/ || exit 1

# Start both backend (Spring Boot) and nginx
# Use a simple shell script as entrypoint to run both processes
CMD ["sh", "-c", "\
  java \
    -XX:+UseContainerSupport \
    -XX:MaxRAMPercentage=75.0 \
    -Djava.security.egd=file:/dev/./urandom \
    -Daddax.drivers.dir=/app/drivers \
    -Dloader.main=com.wgzhao.addax.admin.AdminApplication \
    -cp app.jar \
    org.springframework.boot.loader.launch.PropertiesLauncher \
  & \
  nginx -g 'daemon off;' \
"]
