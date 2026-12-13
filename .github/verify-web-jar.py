"""校验最终 Spring Boot JAR 中的入口引用及全部构建产物，包括按需加载的资源。"""

import sys
from html.parser import HTMLParser
from pathlib import Path, PurePosixPath
from urllib.parse import unquote, urlsplit
from zipfile import ZipFile

PREFIX = 'BOOT-INF/classes/static/desktop/'
RENDERER = Path(__file__).resolve().parents[1] / 'collector-desktop/dist/renderer'


class Entry(HTMLParser):
    def __init__(self):
        super().__init__()
        self.assets = set()
        self.kinds = set()

    def handle_starttag(self, tag, attrs):
        attributes = dict(attrs)
        if tag == 'script':
            kind, url = 'script', attributes.get('src')
        elif tag == 'link':
            rel = (attributes.get('rel') or '').lower().split()
            kind = next((k for k in ('stylesheet', 'modulepreload') if k in rel), None)
            if kind is None:
                return
            url = attributes.get('href')
        else:
            return
        if not url:
            raise SystemExit(f'入口资源地址缺失：{kind}')
        ref = urlsplit(url)
        path = unquote(ref.path)
        if (ref.scheme or ref.netloc or path.startswith('/') or '\\' in path
                or '..' in path.split('/') or '//' in path):
            raise SystemExit(f'入口资源不在相对构建目录内：{url}')
        name = PurePosixPath(path).as_posix()
        suffix = '.css' if kind == 'stylesheet' else '.js'
        if not name.startswith('assets/') or not name.endswith(suffix):
            raise SystemExit(f'入口资源类型或目录不符：{kind} → {name}')
        self.kinds.add(kind)
        self.assets.add(name)


def verify(jar):
    with ZipFile(jar) as archive:
        entries = {}
        for info in archive.infolist():
            if not info.filename.startswith(PREFIX) or info.is_dir():
                continue
            name = info.filename[len(PREFIX):]
            if name in entries or not info.file_size:
                raise SystemExit(f'JAR 中存在重复或空的 Web 资源：{name}')
            entries[name] = info
        if 'index.html' not in entries:
            raise SystemExit('JAR 缺少控制台入口 index.html')
        entry = Entry()
        entry.feed(archive.read(entries['index.html']).decode('utf-8'))
        entry.close()
        if not {'script', 'stylesheet'} <= entry.kinds:
            raise SystemExit('控制台入口必须引用脚本和样式表')
        for name in sorted(entry.assets):
            if name not in entries:
                raise SystemExit(f'JAR 缺少 index.html 引用的资源：{name}')

        # 不用正则猜测压缩脚本的依赖图：与本次同平台的完整产物逐文件对比。
        expected = {p.relative_to(RENDERER).as_posix(): p for p in RENDERER.rglob('*') if p.is_file()}
        if expected.keys() != entries.keys():
            raise SystemExit(f'JAR 与 renderer 不一致，缺少：{sorted(expected.keys() - entries.keys())}，'
                             f'多出：{sorted(entries.keys() - expected.keys())}')
        for name, source in expected.items():
            if source.read_bytes() != archive.read(entries[name]):
                raise SystemExit(f'JAR 与 renderer 的资源内容不同：{name}')
        print(f'控制台入口引用 {len(entry.assets)} 项，全部 {len(entries)} 个 Web 文件与本次构建一致')


if __name__ == '__main__':
    verify(sys.argv[1])
