#!/bin/bash
# Headless Connect IQ simulator UI tests (issue #43).
# Thin wrapper: the driver is run_simulator_ui_tests.py next to this
# script; see README.md in this directory for what it covers, the
# prerequisites, and what still needs a real device.
set -eu
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
exec python3 "$SCRIPT_DIR/run_simulator_ui_tests.py" "$@"
