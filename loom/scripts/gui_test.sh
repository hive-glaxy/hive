#!/usr/bin/env bash
# Loom GUI pure-model unit tests (node:test, zero npm dependencies).
# Usage: ./scripts/gui_test.sh
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT"
exec node --test gui/test/*.test.mjs