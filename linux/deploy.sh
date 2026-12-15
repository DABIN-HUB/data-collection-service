#!/usr/bin/env bash
set -Eeuo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"
umask 077

fail() { printf '部署中止：%s\n' "$*" >&2; exit 1; }
# 与维护向导共用安装目录锁。受管安装不能通过重新执行首装脚本回到旧镜像。
[[ $# == 0 ]] || fail '此入口不接收参数，升级和回退请使用 maintain'
exec 9<.
flock -n 9 || fail '安装目录正被使用或缺少 flock'
# backup 建槽早于 upgrade 登记 .managed；即使备份中断也不能用整组部署绕开停写。
[[ ! -L .maintenance && ! -e .maintenance ]] || fail '已有维护或备份现场，请使用 maintain 核对，禁止整组部署'
command -v docker >/dev/null || fail '缺少 Docker Engine'
[[ "${DOCKER_HOST:-unix:///var/run/docker.sock}" == unix:///var/run/docker.sock && "$(docker context show)" == default ]] || fail '须使用本机默认 Docker 引擎，不切换上下文'
docker compose version >/dev/null 2>&1 || fail '缺少 Docker Compose 插件'
command -v sha256sum >/dev/null || fail '缺少 sha256sum'
command -v openssl >/dev/null || fail '缺少 openssl'
command -v curl >/dev/null || fail '缺少 curl'
case "$(uname -m)" in
  x86_64) host_platform=linux/amd64 ;;
  aarch64) host_platform=linux/arm64 ;;
  *) fail '只支持 x86_64 和 aarch64（64 位 ARM），不支持 32 位 ARM' ;;
esac
[[ "$(id -u)" != 0 ]] || fail '不得以 root 执行；数据库由当前账号与容器同 UID 持有'
[[ -f VERSION && -f SHA256SUMS && -f BUILD-MANIFEST && -f compose.yaml && -s maintain && -s SCHEMA-SHA256 ]] || fail '发行文件不完整'
version="$(< VERSION)"
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || fail '发行版本格式无效'
sha256sum -c --status SHA256SUMS || fail '发行文件校验失败；不要使用损坏的压缩包'
[[ "$(grep -c '^platform=' BUILD-MANIFEST)" == 1 && "$(grep -c '^version=' BUILD-MANIFEST)" == 1 ]] || fail '构建清单版本或平台字段无效'
[[ "$(sed -n 's/^version=//p' BUILD-MANIFEST)" == "$version" ]] || fail '发行版本不匹配'
[[ "$(sed -n 's/^platform=//p' BUILD-MANIFEST)" == "$host_platform" ]] || fail "发行包架构与宿主机不匹配（需要 $host_platform）"
engine="$(docker info --format '{{.OSType}}/{{.Architecture}}')" || fail '无法确认 Docker 平台'
[[ ( "$engine" == "$host_platform" || "$engine" == "linux/$(uname -m)" ) && "${DOCKER_DEFAULT_PLATFORM:-$host_platform}" == "$host_platform" ]] || fail 'Docker 平台不匹配，禁止跨架构部署'
project="wangbincollector-${version//./}"
[[ ! -L data && ! -L logs && ! -L config ]] || fail '发行目录不允许符号链接'
[[ ! -L config/application-release.yml && ! -L config/ops-token && ! -L config/passwd && ! -L .env ]] || fail '发行配置不允许符号链接'
[[ -d config && -f config/application-release.yml.example ]] || fail '发行配置模板缺失'
grep -Eq 'image: ghcr.io/.+@sha256:[a-f0-9]{64}' compose.yaml || fail '镜像没有固定 GHCR 摘要，候选包不能部署'
image_ref="$(sed -n 's/^app_image=//p' BUILD-MANIFEST)"
[[ "$image_ref" =~ ^ghcr\.io/dabin-hub/data-collection-service@sha256:[a-f0-9]{64}$ ]] || fail '构建清单中的镜像摘要无效'
grep -Fxq "    image: $image_ref" compose.yaml || fail 'Compose 镜像与构建清单不一致'
source_sha="$(sed -n 's/^source_sha=//p' BUILD-MANIFEST)"
[[ "$source_sha" =~ ^[a-f0-9]{40}$ && "$(sed -n 's/^config_schema=//p' BUILD-MANIFEST)" == 3 ]] || fail '源码或配置结构版本不符'

# 冻结本次安装的发行清单。旧版目录或丢失凭据时严禁通过首装生成新身份。
pin="$(sha256sum SHA256SUMS | cut -d' ' -f1)"
[[ ! -L .install-pin && ! -L data/data && ! -L data/data.wangbin-installation && ! -L data/data/collector.db ]] || fail '安装身份路径异常'
if [[ -e .install-pin ]]; then
  [[ -f .install-pin && "$(stat -c '%u:%a:%h' .install-pin)" == "$(id -u):600:1" && "$(< .install-pin)" == "$pin" ]] || fail '发行清单与首次安装不一致，禁止覆盖升级'
  [[ -d data/data.wangbin-installation && -s data/data/collector.db && -f .env && -f config/passwd && -f config/ops-token && -f config/application-release.yml ]] || fail '安装证据不完整；勿重建或重置凭据'
  # 同一版本的不同目录共用项目名；清单相同不能证明容器属于此目录。
  for role in app redis; do
    cid="$(docker ps -aq --no-trunc --filter "label=com.docker.compose.project=$project" --filter "label=com.docker.compose.service=$role")" || fail '无法查询原容器'
    [[ "$cid" =~ ^[a-f0-9]{64}$ && "$(docker container inspect --format '{{index .Config.Labels "com.docker.compose.project.working_dir"}}' "$cid")" == "$(pwd -P)" ]] || fail '原容器缺失、重复或不属于此目录，禁止接管'
    [[ "$(docker container inspect --format '{{.Config.Image}}' "$cid")" == "$(sed -n "s/^${role}_image=//p" BUILD-MANIFEST)" ]] || fail '现有容器版本已变，禁止套用首装'
    if [[ "$role" == app ]]; then app_id="$cid"; fi
  done
else
  for item in data/data data/data.wangbin-installation data/collector.db config/ops-token config/application-release.yml config/passwd; do
    [[ ! -e "$item" ]] || fail '发现已有安装，禁止套用首装；请使用独立目录中的 maintain'
  done
  existing="$(docker ps -aq --filter "label=com.docker.compose.project=$project")" || fail '无法核对项目归属'
  volumes="$(docker volume ls -q --filter "name=${project}_redis-data")" || fail '无法核对 Redis 卷归属'
  networks="$(docker network ls -q --filter "name=${project}_default")" || fail '无法核对网络归属'
  [[ -z "$existing$volumes$networks" ]] || fail 'Compose 项目、网络或 Redis 卷已存在，禁止接管'
fi

# 向导只读原 .env；生成凭据前核对实际端口与账号，禁止依靠宿主环境或隐式覆盖文件改变绑定。
settings() { printf 'COLLECTOR_UID=%s\nCOLLECTOR_GID=%s\nCOLLECTOR_PORT=%s\n' "$(id -u)" "$(id -g)" "$port"; }
if [[ -e .env ]]; then
  [[ -f .env && ! -L .env && "$(stat -c '%u:%a:%h' .env)" == "$(id -u):600:1" ]] || fail '.env 所有权或权限异常'
  port="$(sed -n 's/^COLLECTOR_PORT=//p' .env)"
  expected="$(settings | sha256sum)"
  [[ "$(sha256sum < .env)" == "$expected" ]] || fail '.env 须为发行版原始三项，拒绝额外覆盖'
else
  port="${COLLECTOR_PORT:-9090}"
fi
[[ "$port" =~ ^[1-9][0-9]{0,4}$ ]] && (( port <= 65535 )) || fail '监听端口无效'
[[ "${COLLECTOR_PORT:-$port}" == "$port" && "${COLLECTOR_UID:-$(id -u)}" == "$(id -u)" && "${COLLECTOR_GID:-$(id -g)}" == "$(id -g)" ]] || fail '环境变量与安装账号或原端口冲突'
if [[ -e .install-pin ]]; then
  binding="$(docker container inspect --format '{{.Config.User}} {{json .HostConfig.PortBindings}}' "$app_id")" || fail '无法核对原账号和端口'
  printf -v expected_binding '%s:%s {"9090/tcp":[{"HostIp":"127.0.0.1","HostPort":"%s"}]}' "$(id -u)" "$(id -g)" "$port"
  [[ "$binding" == "$expected_binding" ]] || fail '原容器账号或端口与 .env 不一致，禁止启动'
fi

# 只准备外层绑定目录；内层数据目录和保护目录必须由 Java 安装契约排他创建。
if [[ ! -e data ]]; then mkdir -m 700 data; fi
[[ -d data && ! -L data ]] || fail 'SQLite 外层目录异常'
[[ "$(stat -c %u data)" == "$(id -u)" ]] || fail 'SQLite 外层目录所有者与运行账号不一致'
[[ "$(stat -c %a data)" == 700 ]] || fail 'SQLite 外层目录必须为 0700；不自动修改旧数据权限'
if [[ ! -f data/data/collector.db ]] && { [[ -e data/data || -e data/data.wangbin-installation || -e data/collector.db ]]; }; then
  fail '数据库缺失但存在安装证据，拒绝自动创建空库'
fi
if [[ ! -e logs ]]; then mkdir -m 700 logs; fi
[[ -d logs && ! -L logs && "$(stat -c '%u:%a' logs)" == "$(id -u):700" ]] || fail '日志目录须为当前账号 0700'

if [[ ! -e config/application-release.yml && ! -e config/ops-token ]]; then
  token="$(openssl rand -hex 32)" || fail '随机令牌生成失败'
  sed "s/__OPS_TOKEN__/$token/g" config/application-release.yml.example > config/application-release.yml
  printf '%s\n' "$token" > config/ops-token
  chmod 600 config/application-release.yml config/ops-token
  unset token
fi
[[ -f config/application-release.yml && -f config/ops-token && ! -L config/application-release.yml && ! -L config/ops-token ]] || fail '凭据不完整或路径异常，不自动重置'
[[ "$(stat -c %u config/application-release.yml)" == "$(id -u)" && "$(stat -c %a config/application-release.yml)" == 600 ]] || fail '发行配置权限必须为当前账号 0600'
[[ "$(stat -c %u config/ops-token)" == "$(id -u)" && "$(stat -c %a config/ops-token)" == 600 ]] || fail '令牌文件权限必须为当前账号 0600'
! grep -q '__OPS_TOKEN__' config/application-release.yml || fail '发行配置仍有占位符'

if [[ ! -e .env ]]; then
  (set -C; settings > .env) || fail '无法排他登记首装参数'
  [[ "$(stat -c '%u:%a:%h' .env)" == "$(id -u):600:1" ]] || fail '首装参数文件权限异常'
fi
unset COLLECTOR_UID COLLECTOR_GID COLLECTOR_PORT COMPOSE_REMOVE_ORPHANS
compose=(docker compose -p "$project" --env-file .env -f compose.yaml)
"${compose[@]}" config --quiet || fail 'Compose 配置解析失败'
if [[ ! -e .install-pin ]]; then
  "${compose[@]}" pull || fail '镜像拉取失败；请确认 GHCR 可匿名拉取'
  origin="$(docker image inspect --format '{{.Os}}/{{.Architecture}} {{index .Config.Labels "org.opencontainers.image.revision"}} {{index .Config.Labels "org.opencontainers.image.version"}} {{index .Config.Labels "org.opencontainers.image.source"}}' "$image_ref")" || fail '无法核对本机发行镜像'
  [[ "$origin" == "$host_platform $source_sha $version https://github.com/DABIN-HUB/data-collection-service" ]] || fail '镜像平台、源码提交、版本或来源与发行合同不符'
fi
# Java 的 SQLite 所有者核验需要容器 NSS 能按实际宿主 UID 查到用户。
# 仅首次从已固定摘要的镜像复制系统账号表，再补充当前 UID；不触碰已有数据库。
if [[ ! -e config/passwd ]]; then
  docker run --rm --entrypoint cat "$image_ref" /etc/passwd > config/passwd || fail '无法读取发行镜像账号表'
  if ! awk -F: -v uid="$(id -u)" '$3 == uid {found=1} END {exit !found}' config/passwd; then
    printf 'wbcollector-host:x:%s:%s:WangbinCollector:/opt/wangbin-collector:/usr/sbin/nologin\n' "$(id -u)" "$(id -g)" >> config/passwd
  fi
  chmod 644 config/passwd
fi
[[ -f config/passwd && ! -L config/passwd && "$(stat -c %u config/passwd)" == "$(id -u)" && "$(stat -c %a config/passwd)" == 644 ]] || fail '容器账号映射文件权限异常'
awk -F: -v uid="$(id -u)" '$3 == uid {found=1} END {exit !found}' config/passwd || fail '容器账号映射缺少当前 UID'
if [[ ! -e .install-pin ]]; then
  (set -C; printf '%s\n' "$pin" > .install-pin) || fail '无法排他登记首装清单'
  "${compose[@]}" up -d --no-build || fail '容器启动失败，请查看日志（不会清理数据）'
else
  "${compose[@]}" start redis app || fail '原容器启动失败，保留现场，不重建容器或卷'
fi

# /health 可能因为尚无设备报告 DOWN；就绪用 Boot readiness 与网页入口独立判断。
ready=0
for _ in {1..60}; do
  if curl --silent --fail "http://127.0.0.1:$port/collector/actuator/health/readiness" | grep -Eq '"status"[[:space:]]*:[[:space:]]*"UP"' && \
     curl --silent --fail --output /dev/null "http://127.0.0.1:$port/collector/desktop/index.html"; then
    ready=1
    break
  fi
  sleep 2
done
[[ "$ready" == 1 ]] || fail '应用就绪或 Web 入口未通过，请执行 bash logs.sh；数据已保留'
printf '应用已就绪：http://127.0.0.1:%s/collector/desktop/index.html\n' "$port"
printf '运维令牌保存在 config/ops-token（仅当前账号可读）；查看日志：bash logs.sh\n'
