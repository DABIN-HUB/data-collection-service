#!/usr/bin/env bash
set -Eeuo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"
fail() { printf '停止中止：%s\n' "$*" >&2; exit 1; }
[[ $# == 0 && "$(id -u)" != 0 ]] || fail '仅允许原安装账号无参数调用；维护停写不使用整组停止'
exec 9<.
flock -n 9 || { printf '安装目录正被使用或缺少 flock\n' >&2; exit 1; }
[[ ! -L .maintenance && ! -e .maintenance ]] || fail '已有维护或备份现场；单独停写 app，不停止 Redis'
[[ -f .install-pin && ! -L .install-pin && "$(stat -c '%u:%a:%h' .install-pin)" == "$(id -u):600:1" ]] || fail '须在原安装目录操作'
pin="$(sha256sum SHA256SUMS | cut -d' ' -f1)"
[[ "$(< .install-pin)" == "$pin" ]] && sha256sum -c --status SHA256SUMS || fail '首装清单或发行文件变化'
[[ "${DOCKER_HOST:-unix:///var/run/docker.sock}" == unix:///var/run/docker.sock && "$(docker context show)" == default ]] || fail '须使用本机默认 Docker 引擎'
version="$(< VERSION)"
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { printf '发行版本无效\n' >&2; exit 1; }
project="wangbincollector-${version//./}"
# 不能凭版本派生的项目名停服。先核对两侧归属，再按完整 ID 依次停，避免重新解析到其他容器。
declare -A ids
for role in app redis; do
  cid="$(docker ps -aq --no-trunc --filter "label=com.docker.compose.project=$project" --filter "label=com.docker.compose.service=$role")" || fail '无法查询原容器'
  [[ "$cid" =~ ^[a-f0-9]{64}$ && "$(docker container inspect --format '{{index .Config.Labels "com.docker.compose.project.working_dir"}}' "$cid")" == "$(pwd -P)" ]] || fail '原容器缺失、重复或不属于此目录'
  [[ "$(docker container inspect --format '{{.Config.Image}}' "$cid")" == "$(sed -n "s/^${role}_image=//p" BUILD-MANIFEST)" ]] || fail '容器版本与首装不符'
  ids[$role]="$cid"
done
for role in app redis; do
  # 只限制本地等待，不让引擎在超时时强杀应用；未确认 app 退出时不继续停止 Redis。
  timeout 120s docker stop --time -1 "${ids[$role]}" || fail "$role 停止结果未确认，先只读核对，禁止重试"
done
printf '仅停止本产品容器；SQLite 目录及 Redis 数据卷未删除。\n'
