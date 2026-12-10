#!/bin/sh
# The qits-edge image's entrypoint. It runs the edge as uid 1001 (the image's USER).
#
# The two -D flags are the image's historical ENTRYPOINT, verbatim; see the Dockerfile for why each.
set -eu

# THE HEAP AND DIRECT-MEMORY CAPS (qits-2986). Left alone, the native image sizes its maximum heap at
# 80% of the container's memory limit and lets direct buffers grow to the heap's size again, so heap
# + direct + stacks overran the limit. A native image reads no JAVA_TOOL_OPTIONS, so the caps are on
# this command line.
#
# Direct memory is capped twice, at the same value, because two counters exist:
# -XX:MaxDirectMemorySize bounds every ByteBuffer.allocateDirect, and Netty counts its pooled buffers
# against its own counter, whose limit is -Dio.netty.maxDirectMemory. In BYTES: Netty parses it with
# Long.parseLong, and a `192m` would be dropped with a warning.
heap_mib=192
direct_mib=128
set -- -Xmx"${heap_mib}m" -XX:MaxDirectMemorySize="${direct_mib}m" \
  -Dio.netty.maxDirectMemory="$((direct_mib * 1024 * 1024))" "$@"

exec /work/qits-platform-edge -Dquarkus.http.host=0.0.0.0 -Dnetworkaddress.cache.negative.ttl=0 "$@"
