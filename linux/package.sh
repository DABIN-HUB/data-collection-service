#!/usr/bin/env bash
set -Eeuo pipefail
# 第七个参数来自同次 JAR 核对，不能用当前检出的版本回填另一份构件的摘要。
[[ $# == 7 ]] || { printf '用法：package.sh OUTPUT SOURCE_SHA JAR_SHA256 IMAGE_REF amd64|arm64 VERSION EVIDENCE\n' >&2; exit 2; }
output="$1"; source_sha="$2"; jar_sha="$3"; image="$4"; arch="$5"; version="$6"
[[ "$7" =~ ^([a-f0-9]{64}:){6}[1-9][0-9]{0,2}$ ]] || { printf '构建证据格式错误\n' >&2; exit 2; }
IFS=: read -r bound_jar source_hash entry_hash web_hash lock_hash report_hash schema <<< "$7"
[[ "$bound_jar" == "$jar_sha" ]] || { printf '构建证据与 JAR 不一致\n' >&2; exit 2; }
[[ "$source_sha" =~ ^[a-f0-9]{40}$ && "$jar_sha" =~ ^[a-f0-9]{64}$ ]] || { printf '源码或 JAR 校验值无效\n' >&2; exit 2; }
[[ "$arch" == amd64 || "$arch" == arm64 ]] || { printf '发行架构无效\n' >&2; exit 2; }
[[ "$image" == '__APP_IMAGE__' || "$image" =~ ^ghcr\.io/dabin-hub/data-collection-service@sha256:[a-f0-9]{64}$ ]] || { printf '镜像摘要无效\n' >&2; exit 2; }
root="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# 与 maintain 的版本解析范围一致，避免生成向导无法读取的发行包。
[[ "$version" =~ ^(0|[1-9][0-9]{0,8})(\.(0|[1-9][0-9]{0,8})){2}$ ]] || { printf '发行版本无效\n' >&2; exit 2; }
name="WangbinCollector-$version-linux-$arch.tar.gz"
mkdir -p "$output"
output="$(cd "$output" && pwd)"
[[ ! -e "$output/$name" && ! -L "$output/$name" && ! -e "$output/$name.sha256" && ! -L "$output/$name.sha256" ]] || { printf '发行目标已存在，拒绝覆盖\n' >&2; exit 2; }
staging="$(mktemp -d "$output/.wangbin-release.XXXXXXXX")"
trap 'rm -rf -- "$staging"' EXIT
mkdir -p "$staging/WangbinCollector/config"
for file in compose.yaml deploy.sh stop.sh logs.sh maintain; do
  cp "$root/$file" "$staging/WangbinCollector/$file"
done
# 正式发行版本仅由已校验的标签传入，不依赖源码中的候选版本文件。
printf '%s\n' "$version" > "$staging/WangbinCollector/VERSION"
grep -q '__RELEASE_VERSION__' "$root/README.md" || { printf '发行说明缺少版本占位符\n' >&2; exit 2; }
sed "s|__RELEASE_VERSION__|$version|g" "$root/README.md" > "$staging/WangbinCollector/README.md"
! grep -q '__RELEASE_VERSION__' "$staging/WangbinCollector/README.md"
grep -Fxq "# WangbinCollector Linux $version" "$staging/WangbinCollector/README.md"
cp "$root/../LICENSE" "$root/../THIRD-PARTY-NOTICES.md" "$staging/WangbinCollector/"
cp "$root/config/application-release.yml.example" "$staging/WangbinCollector/config/"
if [[ "$image" != '__APP_IMAGE__' ]]; then
  sed -i "s|__APP_IMAGE__|$image|g" "$staging/WangbinCollector/compose.yaml"
fi
printf 'version=%s\nsource_sha=%s\njava=17\nplatform=linux/%s\nfrontend_build=npm ci --prefix collector-desktop && npm --prefix collector-desktop run build:web\njar_build=mvn -B -ntp -pl collector-boot -am package -Dmaven.test.skip=true\nmaven_artifact_version=0.0.1-SNAPSHOT\njar_sha256=%s\napp_image=%s\nredis_image=%s\n' \
  "$version" "$source_sha" "$arch" "$jar_sha" "$image" \
  'redis:7-alpine@sha256:c5d34a98396a4775e223c74e929162c35c5a2182901ba26b50ade939941ce14b' \
  > "$staging/WangbinCollector/BUILD-MANIFEST"
printf 'build_evidence=%s\nsource_inventory_sha256=%s\nweb_entry_sha256=%s\nweb_inventory_sha256=%s\nlock_sha256=%s\ncandidate_sha256=%s\nconfig_schema=%s\nsignature=NOT_PROVIDED\n' \
  "$7" "$source_hash" "$entry_hash" "$web_hash" "$lock_hash" "$report_hash" "$schema" \
  >> "$staging/WangbinCollector/BUILD-MANIFEST"
# 只分发与本次构建同源的结构指纹，不把迁移脚本或任意 SQL 执行入口带入向导。
python3 -I -B "$root/schema-catalog" "$schema" > "$staging/WangbinCollector/SCHEMA-SHA256"
(
  cd "$staging/WangbinCollector"
  # 两种原生打包入口都要求实际交付的 CLI 可加载；帮助入口不访问 Docker、安装目录或数据库。
  python3 -I -B ./maintain --help >/dev/null
  sha256sum VERSION BUILD-MANIFEST LICENSE THIRD-PARTY-NOTICES.md README.md compose.yaml deploy.sh stop.sh logs.sh maintain SCHEMA-SHA256 config/application-release.yml.example > SHA256SUMS
)
archive="$output/$name"
tar -C "$staging" -czf "$archive" WangbinCollector
[[ -f "$archive" ]] || exit 1
(cd "$output" && sha256sum "$name" > "$name.sha256")
printf '发行包：%s\n' "$archive"
