"""从同一构建目录及最终 JAR 生成外置交付证据；不读取业务配置或签名材料。"""

import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import platform
import re
import subprocess
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
WEB = 'BOOT-INF/classes/static/desktop/'
RECIPES = {
    'ci': 'mvn -B -ntp -Dmaven.test.skip=true clean package',
    'linux': 'mvn -B -ntp -pl collector-boot -am package -Dmaven.test.skip=true',
    'windows': 'mvn -B -ntp -pl collector-boot -am -Dmaven.test.skip=true clean package',
}


def file_hash(path):
    if not path.is_file() or path.is_symlink() or not path.stat().st_size:
        raise SystemExit('拒绝空文件、链接或不存在的构件')
    digest = hashlib.sha256()
    with path.open('rb') as source:
        for block in iter(lambda: source.read(1024 * 1024), b''):
            digest.update(block)
    return digest.hexdigest()


def execute(*args):
    return subprocess.check_output(args, cwd=ROOT, text=True, encoding='utf-8', errors='replace',
                                   stderr=subprocess.STDOUT, timeout=120).strip()


def tool_versions():
    suffix = '.cmd' if os.name == 'nt' else ''
    output = re.sub(r'\x1b\[[0-9;]*m', '', execute('mvn' + suffix, '--version'))
    versions = {}
    for key, pattern, text in [('maven', r'Apache Maven ([\d.]+)', output),
                               ('java', r'Java version: (17[.\d+-]*)\b', output),
                               ('npm', r'^([.\d]+)$', execute('npm' + suffix, '--version'))]:
        match = re.search(pattern, text, re.MULTILINE)
        if not match:
            raise SystemExit('无法核实构建工具版本或不是 Java 17：' + key)
        versions[key] = match.group(1)
    return versions


def inspect_jar(jar):
    digest = file_hash(jar)
    execute('node', 'collector-desktop/scripts/record-build-origin.mjs', '--check')
    with ZipFile(jar) as archive:
        names = archive.namelist()
        if len(set(names)) != len(names):
            raise SystemExit('构件条目重复')
        manifest = archive.read(WEB + 'build-origin.json')
        if manifest != (ROOT / 'collector-desktop/dist/renderer/build-origin.json').read_bytes():
            raise SystemExit('随包来源与构建目录不符')
        origin = json.loads(manifest)
        if origin['revision'] != execute('git', 'rev-parse', 'HEAD'):
            raise SystemExit('构建提交不符')
        assets = {n[len(WEB):]: hashlib.sha256(archive.read(n)).hexdigest() for n in names
                  if n.startswith(WEB) and not n.endswith('/') and n != WEB + 'build-origin.json'}
        inventory = ''.join(json.dumps([key, assets[key]], ensure_ascii=False, separators=(',', ':')) + '\n'
                            for key in sorted(assets, key=lambda s: s.encode('utf-16-be')))
        if (len(assets) != origin['webCount'] or assets.get('index.html') != origin['entrySha256']
                or hashlib.sha256(inventory.encode('utf-8')).hexdigest() != origin['webSha256']):
            raise SystemExit('随包入口或资源集摘要不一致')
        modules = [n for n in names if re.fullmatch(r'BOOT-INF/lib/collector-config-sqlite-[^/]+\.jar', n)]
        if len(modules) != 1:
            raise SystemExit('无法确认唯一配置模块')
        with ZipFile(io.BytesIO(archive.read(modules[0]))) as sqlite:
            files = sorted(n for n in sqlite.namelist() if re.fullmatch(r'db/migration/V\d{3}__[^/]+\.sql', n))
            if not files or [int(Path(n).name[1:4]) for n in files] != list(range(1, len(files) + 1)):
                raise SystemExit('结构迁移序列不完整')
            migrations = {Path(n).name: hashlib.sha256(sqlite.read(n)).hexdigest() for n in files}
            source = ROOT / 'collector-config-sqlite/src/main/resources/db/migration'
            if migrations != {p.name: file_hash(p) for p in source.glob('V*.sql')}:
                raise SystemExit('随包迁移与本次源码不一致')
    if digest != file_hash(jar):
        raise SystemExit('检查期间构件被修改')
    return origin, assets, migrations, digest


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('jar', type=Path)
    parser.add_argument('output', type=Path)
    parser.add_argument('--recipe', choices=RECIPES, required=True)
    parser.add_argument('--artifact', type=Path, action='append', default=[])
    parser.add_argument('--clean-source', action='store_true')
    args = parser.parse_args()
    origin, assets, migrations, digest = inspect_jar(args.jar)
    if args.clean_source and origin['modified'] is not False:
        raise SystemExit('正式流水线禁止使用有未提交修改的构建')
    artifacts = {path.name: file_hash(path) for path in args.artifact}
    if len(artifacts) != len(args.artifact):
        raise SystemExit('构件重名')
    report = {'format': 1, 'status': 'CANDIDATE', 'origin': origin, 'resources': assets,
              'tools': {**tool_versions(), 'node': origin['node'], 'host': platform.system() + '/' + platform.machine()},
              'recipe': RECIPES[args.recipe], 'renderer': 'npm ci --prefix collector-desktop && npm --prefix collector-desktop run build:web',
              'jarSha256': digest, 'schema': len(migrations), 'migrations': migrations,
              'image': None, 'signature': None, 'artifacts': artifacts,
              'rollback': '仅使用相容程序与停写备份，不得用旧程序打开升级后的库或覆盖新写入。'}
    with args.output.open('x', encoding='utf-8', newline='\n') as out:
        json.dump(report, out, indent=2, ensure_ascii=False, sort_keys=True)
        out.write('\n')
    print('候选清单 SHA-256：' + file_hash(args.output))
    if args.recipe == 'linux':
        # 仅把固定格式的摘要/版本交给架构作业，不向命令行注入工作区文件名。
        fields = [digest, origin['sourceSha256'], origin['entrySha256'], origin['webSha256'],
                  origin['lockSha256'], file_hash(args.output), str(len(migrations))]
        if not all(re.fullmatch(r'[0-9a-f]{64}', v) for v in fields[:-1]):
            raise SystemExit('无效构建摘要')
        if os.environ.get('GITHUB_OUTPUT'):
            with open(os.environ['GITHUB_OUTPUT'], 'a', encoding='utf-8') as out:
                print('evidence=' + ':'.join(fields), file=out)


if __name__ == '__main__':
    main()
