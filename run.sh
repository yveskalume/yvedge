#!/usr/bin/env bash
# Builds the web UI if needed and starts YvEdge at http://127.0.0.1:8787
set -euo pipefail
cd "$(dirname "$0")"
if [ ! -d web/node_modules ]; then (cd web && npm install); fi
if [ ! -f web/dist/index.html ] || [ -n "$(find web/src -newer web/dist/index.html -print -quit)" ]; then
  (cd web && npm run build)
fi
exec ./gradlew :server:run --console=plain
