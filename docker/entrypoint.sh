#!/bin/sh
# The qits-edge image's entrypoint. It starts as root only so the private edge can bring up wg0, and
# in EVERY mode hands over to qits-edge-init, which drops to uid 1001 (gid 0, no supplementary
# groups) and execs the edge — so the proxy never runs as root, public or private.
#
# QITS_VARIANT is set by qits-deployments on a variant's container and on nothing else: `private` is
# the private edge (.config/qits/deployments.private.yml), which also needs wg0. `overlay`, the overlay
# edge (.config/qits/deployments.overlay.yml, qits-2304), has no tunnel and so takes the same path as
# the public edge: no wg0, no device, no ip_forward refusal. Any other value, or none, is the public
# edge, which runs exactly as it did under `USER 1001`.
#
# The two -D flags are the image's historical ENTRYPOINT, verbatim; see the Dockerfile for why each.
set -eu

# THE HEAP AND DIRECT-MEMORY CAPS, per edge (qits-2986). Left alone, the native image sizes its
# maximum heap at 80% of the container's memory limit and lets direct buffers grow to the heap's size
# again, so heap + direct + stacks overran the limit and swarm's cgroup killed qits-edge-private twice
# (192m, then 384m) under private-network downloads. Each edge's `memory:` is its pair plus at least
# 192m of headroom for what neither cap counts: thread stacks, the image heap and native allocations.
# The overlay edge ran out of heap at -Xmx192m on 2026-12-04 and now has 448m.
#
# They live HERE, keyed by QITS_VARIANT, because nothing else can carry them per edge: a native image
# reads no JAVA_TOOL_OPTIONS, so a cap has to be on this command line; a deployments file has no
# environment of its own to declare (image_defaults only retires settings); and a variant holds no
# settings (owner ruling). Change a pair and that edge's `memory:` together — the deployments file
# names the pair it sizes for — and keep `memory:` above heap + direct.
#
# Direct memory is capped twice, at the same value, because two counters exist. -XX:MaxDirectMemorySize
# is SubstrateVM's own runtime option, what jdk.internal.misc.VM.maxDirectMemory() answers, and so the
# bound on every ByteBuffer.allocateDirect. Netty in a Quarkus native image allocates WITHOUT that
# path — Quarkus keeps Unsafe on (io.netty.noUnsafe=false) and registers DirectByteBuffer's raw
# constructor, so Netty counts its pooled buffers against a counter of its own, whose limit is
# -Dio.netty.maxDirectMemory or else an estimate that is not guaranteed to see the first flag. Netty's
# PlatformDependent is initialised at run time (Quarkus pre-init), so the -D here is the one it reads.
# In BYTES: Netty parses it with Long.parseLong, and a `192m` would be dropped with a warning — no cap.
case "${QITS_VARIANT:-}" in
  private) heap_mib=512 direct_mib=256 ;;
  overlay) heap_mib=448 direct_mib=192 ;;
  *)       heap_mib=192 direct_mib=128 ;;
esac
set -- -Xmx"${heap_mib}m" -XX:MaxDirectMemorySize="${direct_mib}m" \
  -Dio.netty.maxDirectMemory="$((direct_mib * 1024 * 1024))" "$@"

if [ "${QITS_VARIANT:-}" = private ]; then
  exec /usr/local/bin/qits-edge-init --wireguard -- \
    /work/qits-platform-edge -Dquarkus.http.host=0.0.0.0 -Dnetworkaddress.cache.negative.ttl=0 "$@"
else
  exec /usr/local/bin/qits-edge-init -- \
    /work/qits-platform-edge -Dquarkus.http.host=0.0.0.0 -Dnetworkaddress.cache.negative.ttl=0 "$@"
fi
