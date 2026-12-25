#!/bin/bash
# Copy the latest Garmin watch build and safely unmount the watch.
set -euo pipefail

src="/tmp/route.prg"
mount_point="/run/media/$USER/GARMIN"
dest_dir="$mount_point/GARMIN/APPS"

if [[ ! -f "$src" ]]; then
  echo "見つかりません: $src" >&2
  exit 1
fi

if [[ ! -d "$dest_dir" ]]; then
  echo "Garminがマウントされていません。" >&2
  echo "時計画面で「Use mass storage?」が出たら Yes を選んでから、もう一度実行してください。" >&2
  exit 1
fi

cp "$src" "$dest_dir/"
sync
echo "コピー完了: $(stat -c %s "$src") bytes"

device="$(findmnt -no SOURCE "$mount_point" || true)"
if [[ -n "$device" ]]; then
  udisksctl unmount -b "$device"
  echo "アンマウント完了。ケーブルを抜いて、時計でアプリを起動してください。"
else
  echo "アンマウント先を特定できませんでした。ファイルマネージャーの取り出しボタンを使ってください。" >&2
fi
