# QITS_DOMAIN is the platform's public domain; the release recipes pass it in as
# `--opt build-arg:QITS_DOMAIN`. Declared global (above the first FROM) so the FROM lines below can
# read it too, not just the RUN lines inside a stage.
ARG QITS_DOMAIN=wohlben.eu

# qits-platform-edge as a GraalVM-native container IMAGE — the same shape as qits-gateway's: a
# Mandrel builder stage compiles the binary, a minimal runtime stage carries only it.
#
# This file is not how the binary is built; it is how the binary is SHIPPED. `.sdkmanrc` names a
# GraalVM (25.0.2-graalce), so `sdk env && ./mvnw package -Dnative` produces target/qits-platform-edge
# locally with no container involved. What this Dockerfile adds is the image around it — and,
# incidentally, a way for a machine with no GraalVM to still get a binary, since the builder stage
# brings its own native-image.
#
# Native matters more here than anywhere else on the platform. This process binds the host's only
# public port: nothing is reachable until it is up, and every restart of it is an outage of
# everything. Native gives it a ~50ms start and a footprint in tens of megabytes, so restarting the
# front door is a non-event.
#
# There is NO client stage, unlike qits-gateway's: this service serves no page, so there is no
# bundle to build beforehand and no build context to prepare. Build from the repo root:
#
#     docker build -t qits/platform-edge:latest -f docker/Dockerfile .
#
# --- stage `build`: native-compile ---------------------------------------------------------------
# The builder JDK MUST be 25: native-image cannot read bytecode newer than its own JDK, and this
# project targets release 25.
#
# `mirror.qits.$QITS_DOMAIN/quay/…` is qits-mirror's pull-through mirror of quay.io: the first build
# fetches the image from upstream and caches it, every later build is served from local disk. The
# tag is upstream's, unchanged — the mirror revalidates it, so `jdk-25` still moves when quay moves
# it.
FROM mirror.qits.${QITS_DOMAIN}/quay/quarkus/ubi9-quarkus-mandrel-builder-image:jdk-25 AS build
USER root
WORKDIR /src

# Fetch the Maven distribution first, keyed only on the wrapper files, so a source-only change does
# not re-download it.
COPY mvnw .
COPY .mvn/ .mvn/
RUN ./mvnw --version

# The whole tree, not a file list — see .dockerignore for why that is affordable.
COPY . .

# The edge now consumes qits-eventstream from the platform Maven repository. Both platform hosts are
# code plus one input, the public domain:
#
#   https://registry.qits.$QITS_DOMAIN/artifacts/maven/maven   hosted Maven (qits-artifacts)
#   https://mirror.qits.$QITS_DOMAIN/mirror/maven/central      Maven Central cache (qits-mirror)
#
# The RUN below derives both and exports them for that RUN alone; `.qits-maven-settings.xml` reads
# them as ${env.…}, mirroring the `qits-maven` repository id onto the first and Central onto the
# second — an exact id match, which is what gets past Maven's external:http:* blocker without
# weakening it. The CI recipe passes QITS_DOMAIN; the default is the live platform's.
ARG QITS_DOMAIN=wohlben.eu

# -Dnative flips quarkus.native.enabled (this project carries its own `native` profile). Cap
# native-image RAM so the build is deterministic on small machines.
#
# -DskipTests, deliberately: the suite has already run in the pipeline step that reached this build,
# and running it here would fork a second Quarkus per class inside a builder image for no new
# information. A red suite must stop the pipeline, not the image.
#
# The two secrets are mounted in FILE form (`/run/secrets/<id>`, read into this command's own
# environment) and never the `env=` mount form these lines used to carry: `env=` needs a dockerfile
# frontend the BUILDER chooses, and since the builds moved to the platform's buildkitd the frontend
# is the builder's to pick rather than this file's. Absent secrets leave both variables empty, so a
# hand build without them still starts and fails at the first 401 with Maven naming the host.
#
# --- the Maven cache (qits-3025) ------------------------------------------------------------------
# Downloads are kept between builds in a cache mount, so a build fetches only what is new. The local
# repository is SPLIT: downloads go to `repository/cached/` (the mount, shared by every build on the
# node) and anything this build installs goes to `repository/installed/`, which is not mounted and
# is thrown away with the layer. So nothing a build installs can reach the shared cache.
# Builds on one node use the mount at the same time, so the resolver takes file locks, kept inside
# the mount so that all builds see the same lock files. Timeouts are in `.mvn/maven.config`.
# This is temporary: the shared cache goes again when the node Maven mirror lands (qits-3027).
RUN --mount=type=secret,id=qits-client-id \
    --mount=type=secret,id=qits-client-secret \
    --mount=type=cache,id=qits-maven-cached,target=/root/.m2/repository/cached \
    QITS_MAVEN_AUTH_USR="$(cat /run/secrets/qits-client-id 2>/dev/null || true)" \
    QITS_MAVEN_AUTH_PSW="$(cat /run/secrets/qits-client-secret 2>/dev/null || true)" \
    QITS_MAVEN_REPOSITORY_URL="https://registry.qits.$QITS_DOMAIN/artifacts/maven/maven" \
    QITS_MAVEN_CENTRAL_URL="https://mirror.qits.$QITS_DOMAIN/mirror/maven/central" \
    ./mvnw -B -ntp -s .qits-maven-settings.xml package -pl service -am -Dnative -DskipTests \
      -Daether.enhancedLocalRepository.split=true \
      -Daether.enhancedLocalRepository.splitRemoteRepository=true \
      -Daether.syncContext.named.factory=file-lock \
      -Daether.syncContext.named.nameMapper=file-gav \
      -Daether.syncContext.named.basedir.locksDir=/root/.m2/repository/cached/.locks \
      -Dqits.maven.repository.url="https://registry.qits.$QITS_DOMAIN/artifacts/maven/maven" \
      -Dquarkus.native.native-image-xmx=4g \
      org.cyclonedx:cyclonedx-maven-plugin:2.9.1:makeBom \
      -DoutputFormat=json -DoutputName=sbom -DschemaVersion=1.6 \
      -Dcyclonedx.skipNotDeployed=false
# cyclonedx.skipNotDeployed=false is LOAD-BEARING, measured on qits-artifacts-service's first SBOM
# release (2026.902.45658): the service module skips maven-deploy — it ships as this image, not as a
# jar — and the plugin SKIPS deploy-skipping modules by default, with a green build and one INFO
# line. The sbom stage's COPY then fails on a file nothing wrote. The spelling matters too: the bare
# -DskipNotDeployed=false is silently ignored; only the cyclonedx.-prefixed one reaches the plugin.

# --- stage `wireguard`: the private edge's two Go binaries ----------------------------------------
# Both are static (CGO_ENABLED=0) and stripped, so they need nothing from the runtime image, and both
# are only ever run by the private edge (QITS_VARIANT=private) — see README.md, "The private edge":
#
#   wireguard-go     userspace WireGuard: swarm can neither load a kernel module nor share a network
#                    namespace between services, so the tunnel lives in this container. Installed as
#                    the module golang.zx2c4.com/wireguard at the pseudo-version of tag 0.0.20250522
#                    (commit f333402bd9cb); the checksum database pins its content.
#   qits-edge-init   docker/edge-init, ours: as root, brings up wg0 (with --wireguard), then drops to
#                    uid 1001 and execs the edge. Its one dependency, golang.org/x/sys, is pinned by
#                    go.sum. CI vets and tests it (docker/go-check.sh, run by the service's verify).
#
# Every module comes through the platform's GOPROXY (epic qits-3101), never from proxy.golang.org:
# qits-artifacts' hosted modules, then qits-mirror's cache of proxy.golang.org, then off. A recipe
# that passes GOPROXY and GONOSUMDB as build args wins; otherwise both are derived from QITS_DOMAIN,
# the same addresses the CI lease sets. Both hosts are gated: the RUN turns the two build secrets
# (java-service's pair, the token subject and the token) into a netrc for them, which go reads for
# proxy requests. The netrc lives in /tmp for this RUN only and is removed before the layer is kept.
# GOTOOLCHAIN=local: a go.mod asking for a newer Go fails instead of downloading one.
#
# The stage also writes the Go half of the image's SBOM: cyclonedx-gomod (v1.10.0, the last that
# builds with Go 1.25) describes both binaries from their build info, and docker/sbom-merge adds them
# to the service's CycloneDX document in the `sbom` stage below.
#
# `mirror.qits.$QITS_DOMAIN/hub/…` is the same pull-through mirror, pointed at Docker Hub.
FROM mirror.qits.${QITS_DOMAIN}/hub/library/golang:1.25 AS wireguard
ARG QITS_DOMAIN=wohlben.eu
ARG GOPROXY=
ARG GONOSUMDB=
ENV CGO_ENABLED=0 GOTOOLCHAIN=local GOFLAGS=-trimpath GOBIN=/out
WORKDIR /src
COPY docker/edge-init/ /src/edge-init/
COPY docker/sbom-merge/ /src/sbom-merge/
RUN --mount=type=secret,id=qits-client-id \
    --mount=type=secret,id=qits-client-secret \
    set -eu; \
    export GOPROXY="${GOPROXY:-https://registry.qits.$QITS_DOMAIN/artifacts/go/go,https://mirror.qits.$QITS_DOMAIN/mirror/go/golang,off}"; \
    export GONOSUMDB="${GONOSUMDB:-qits.$QITS_DOMAIN}"; \
    export NETRC=/tmp/qits-netrc; \
    ( umask 077; \
      id="$(cat /run/secrets/qits-client-id 2>/dev/null || true)"; \
      secret="$(cat /run/secrets/qits-client-secret 2>/dev/null || true)"; \
      : > "$NETRC"; \
      if [ -n "$id" ] && [ -n "$secret" ]; then \
        for host in "registry.qits.$QITS_DOMAIN" "mirror.qits.$QITS_DOMAIN"; do \
          printf 'machine %s login %s password %s\n' "$host" "$id" "$secret" >> "$NETRC"; \
        done; \
      fi ); \
    go install -ldflags '-s -w' golang.zx2c4.com/wireguard@v0.0.0-20250521234502-f333402bd9cb; \
    mv /out/wireguard /out/wireguard-go; \
    (cd /src/edge-init && go build -ldflags '-s -w' -o /out/qits-edge-init .); \
    (cd /src/sbom-merge && go build -o /usr/local/bin/qits-sbom-merge .); \
    GOBIN=/usr/local/bin go install github.com/CycloneDX/cyclonedx-gomod/cmd/cyclonedx-gomod@v1.10.0; \
    rm -f "$NETRC"; \
    mkdir -p /sbom; \
    cyclonedx-gomod bin -json -output /sbom/qits-edge-init.json /out/qits-edge-init; \
    cyclonedx-gomod bin -json -output /sbom/wireguard-go.json /out/wireguard-go

# --- sbom ----------------------------------------------------------------------------------------
# The image's CycloneDX document, exported so the release step can PUT it to the platform's SBOM
# store: the service module's, with the two Go binaries added (docker/sbom-merge). Stages rather than
# a layer of the runtime image, and BEFORE the runtime stage on purpose: the last stage is what a
# plain `docker build` builds, and that must stay the image. The release step reaches this one with
# `--target sbom --output type=local` using the SAME args and secrets as the image build, so every
# layer above is a cache hit and the export costs seconds. `makeBom` rides on the mvnw invocation
# above rather than a second one, for the same cache reason — one RUN, one layer, one truth.
FROM wireguard AS sbom-merge
COPY --from=build /src/service/target/sbom.json /sbom/service.json
RUN qits-sbom-merge /sbom/service.json /sbom/qits-edge-init.json /sbom/wireguard-go.json \
      > /sbom/sbom.json

FROM scratch AS sbom
COPY --from=sbom-merge /sbom/sbom.json /sbom.json

# --- runtime -------------------------------------------------------------------------------------
# `mirror.qits.$QITS_DOMAIN/redhat/…` is the same mirror, pointed at registry.access.redhat.com.
FROM mirror.qits.${QITS_DOMAIN}/redhat/ubi9/ubi-minimal:9.6
WORKDIR /work

# `quarkus.package.output-name` names the binary `qits-platform-edge` (no -runner suffix), so the
# process is identifiable in `ps` / `docker top`.
COPY --from=build --chown=1001:root /src/service/target/qits-platform-edge /work/qits-platform-edge
RUN chmod +x /work/qits-platform-edge

# Root-owned and run only by the entrypoint: the private edge's tunnel, and the init helper every
# edge starts through.
COPY --from=wireguard /out/wireguard-go /out/qits-edge-init /usr/local/bin/
COPY docker/entrypoint.sh /work/entrypoint.sh
RUN chmod 0755 /work/entrypoint.sh /usr/local/bin/wireguard-go /usr/local/bin/qits-edge-init

EXPOSE 8080
# ROOT, and only for the entrypoint's first milliseconds. The private edge has to create /dev/net/tun,
# start wireguard-go and configure wg0, which needs root and NET_ADMIN; `USER 1001` would make that
# impossible. The edge itself still never runs as root, on either edge: docker/entrypoint.sh hands
# every start to qits-edge-init, which drops to uid 1001, gid 0, no supplementary groups — and so no
# capabilities — before it execs the binary. The public edge therefore runs exactly as it did.
#
# HOME is stated because docker derives it from USER: under `USER 1001`, which has no passwd entry,
# it was `/`; under root it would be /root, a directory uid 1001 cannot write.
USER root
ENV HOME=/

# The environment list is configuration: pass it as env (QITS_EDGE_ENVIRONMENTS=prod,dev and
# QITS_EDGE_DEFAULT_ENVIRONMENT=prod) or mount an application.properties next to the binary. The
# deployer must publish the port — `-p 8080:8080` — because this is the one container on the host
# that is reached from outside docker. See README.md.
#
# networkaddress.cache.negative.ttl=0 because under swarm a gateway's DNS name appears only once its
# task passes its healthcheck, and the JDK caches a FAILED lookup for 10s by default — so the edge
# would keep answering 502 for up to ten seconds after a gateway became resolvable. It has to be
# this JDK property: quarkus.vertx.resolver.cache-negative-time-to-live is inert while
# quarkus.vertx.use-async-dns stays false (the default), which sets vertx.disableDnsResolver=true
# and puts every lookup through the JDK's blocking resolver. GraalVM native reads the property at
# runtime, so the entrypoint is where it belongs. docker/entrypoint.sh passes both, verbatim, to
# every edge.
ENTRYPOINT ["/work/entrypoint.sh"]
