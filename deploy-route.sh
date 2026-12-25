#!/bin/bash
# Compatibility wrapper: the canonical deploy script is watch/deploy-route.sh.
set -euo pipefail
script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
exec "$script_dir/watch/deploy-route.sh" "$@"
