#!/bin/bash
# Copy a Garmin watch build and safely unmount the watch.
#
# Usage:
#   watch/deploy-route.sh [path-to-route.prg]
#
# The source defaults to watch/bin/route.prg (override with the first
# argument or $ROUTE_PRG). It deliberately never defaults to
# /tmp/route.prg, where a stale build could be deployed by accident.
# The watch mount point defaults to /run/media/$USER/GARMIN
# (override with $GARMIN_MOUNT).
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
src="${1:-${ROUTE_PRG:-$script_dir/bin/route.prg}}"
mount_point="${GARMIN_MOUNT:-/run/media/$USER/GARMIN}"
dest_dir="$mount_point/GARMIN/APPS"
dest="$dest_dir/route.prg"

if [[ ! -f "$src" ]]; then
  echo "見つかりません: $src" >&2
  echo "使い方: $0 [route.prgのパス]（環境変数 ROUTE_PRG / GARMIN_MOUNT でも上書き可）" >&2
  exit 1
fi

if [[ ! -d "$dest_dir" ]]; then
  echo "Garminがマウントされていません: $dest_dir" >&2
  echo "時計画面で「Use mass storage?」が出たら Yes を選んでから、もう一度実行してください。" >&2
  exit 1
fi

src_sha="$(sha256sum "$src" | awk '{print $1}')"
echo "配置元: $src"
echo "サイズ: $(stat -c %s "$src") bytes"
echo "更新時刻: $(stat -c %y "$src")"
echo "SHA-256: $src_sha"

cp "$src" "$dest"
sync

dest_sha="$(sha256sum "$dest" | awk '{print $1}')"
if [[ "$dest_sha" != "$src_sha" ]]; then
  echo "配置後のSHA-256が一致しません: $dest_sha" >&2
  exit 1
fi
echo "コピー完了・SHA-256一致確認済み"

device="$(findmnt -no SOURCE "$mount_point" || true)"
if [[ -n "$device" ]]; then
  udisksctl unmount -b "$device"
  echo "アンマウント完了。ケーブルを抜いて、時計でアプリを起動してください。"
else
  echo "アンマウント先を特定できませんでした。ファイルマネージャーの取り出しボタンを使ってください。" >&2
fi
