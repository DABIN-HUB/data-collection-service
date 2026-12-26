#!/usr/bin/env bash
set -euo pipefail
# 与 Windows 共用同一套目标归属和回执校验，拒绝忽略额外参数。
if (( $# )); then
  printf '%s\n' '请使用隔离负载环境变量，不接受命令行参数。' >&2
  exit 2
fi
exec python3 -I -X utf8 "$(dirname -- "$0")/isolated_soak.py"
