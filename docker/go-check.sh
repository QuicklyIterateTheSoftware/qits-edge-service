#!/bin/sh
# Vets and tests every Go module in this repository (docker/edge-init, docker/sbom-merge) and writes
# the reports CI reads (epic qits-3101). The service's `mvn verify` runs this script, so the
# java-service QA step runs the Go tests too: a java-service recipe has no Go step, and a repository
# slot would replace the recipe's whole QA slot.
#
#   .qits-reports/go-<module>.xml         gotestsum's JUnit, one per module (docker-edge-init, ...)
#   .qits-reports/go-cover-<module>.out   the module's coverprofile
#
# Modules come from GOPROXY, which the CI lease sets to the platform's registry and mirror. In CI
# (QITS_CI=true) a missing go or gotestsum fails. Elsewhere, without go the script skips the Go
# tests, and without gotestsum it runs `go test` without reports.
set -eu

root=$(cd "$(dirname "$0")/.." && pwd -P)
reports="$root/.qits-reports"
ci=${QITS_CI:-false}

if ! command -v go >/dev/null 2>&1; then
  if [ "$ci" = true ]; then
    echo "go-check: go is not on PATH, and CI must run the Go tests" >&2
    exit 1
  fi
  echo "go-check: go is not on PATH, so the Go tests do not run here (CI runs them)"
  exit 0
fi
if ! command -v gotestsum >/dev/null 2>&1 && [ "$ci" = true ]; then
  echo "go-check: gotestsum is not on PATH, and CI must report the Go tests" >&2
  exit 1
fi

cd "$root"
modules=$(find . \( -name .git -o -name node_modules -o -name target -o -name vendor \
  -o -name testdata \) -prune -o -type f -name go.mod -print | sed 's#/go\.mod$##' | sort)

# Keep going after a failure, so every module reports; fail at the end.
status=0
for dir in $modules; do
  tag=$(printf '%s' "${dir#./}" | tr -c 'A-Za-z0-9._-' '-')
  echo "go-check: go vet and go test in $dir"
  (cd "$dir" && go vet ./...) || status=1
  if command -v gotestsum >/dev/null 2>&1; then
    mkdir -p "$reports"
    (cd "$dir" && gotestsum --junitfile "$reports/go-$tag.xml" -- \
      -coverprofile="$reports/go-cover-$tag.out" ./...) || status=1
  else
    (cd "$dir" && go test ./...) || status=1
  fi
done
exit "$status"
