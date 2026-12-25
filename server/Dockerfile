# Build the fat-ish distribution with Gradle, then run it on a JRE-only image so
# the Soniox key never sits in a layer alongside a toolchain that could print it.
#
# Both images are pinned to a digest because their tags move, so an unpinned deploy takes
# whatever was published that day. Dependabot (.github/dependabot.yml) raises the digests,
# as a pinned image gets no security fixes by itself.
FROM eclipse-temurin:21-jdk@sha256:a23dfdaf46f0fed2a5332565fe504fc02cfe0149ca68f6a58722ab96020cf68d AS build
WORKDIR /src

# Copy the wrapper and build scripts first so dependency resolution caches across
# source-only changes.
COPY gradlew ./
COPY gradle ./gradle
COPY settings.gradle.kts build.gradle.kts ./
# settings.gradle.kts includes build-logic, and :server applies its apollo.kotlin.jvm
# convention plugin.
COPY build-logic ./build-logic
COPY server/build.gradle.kts ./server/

# `settings.gradle.kts` includes the Android/KMP modules, whose plugins are not
# needed (and not resolvable) here. -PserverOnly prunes them; see settings.gradle.kts.
RUN ./gradlew --no-daemon -PserverOnly=true :server:dependencies --configuration runtimeClasspath > /dev/null 2>&1 || true

COPY server/src ./server/src
RUN ./gradlew --no-daemon -PserverOnly=true :server:installDist

FROM eclipse-temurin:21-jre@sha256:29a28010cbba870b62ada5c495c258393aef8476c9ba886059de4901024bbd6b
WORKDIR /app
COPY --from=build /src/server/build/install/server ./
ENV PORT=8080
EXPOSE 8080
CMD ["./bin/server"]
