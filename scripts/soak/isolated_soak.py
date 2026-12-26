"""只对本机专用 Compose 项目运行模拟负载，不接受外部服务地址。"""

from datetime import datetime
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time
import xml.etree.ElementTree as ET


ROOT = Path(__file__).resolve().parents[2]
CLASS = 'com.wangbin.collector.soak.RealEnvironmentSoakIT'
PORTS = {'redis': 6379, 'tdengine': 6041, 'mqtt': 1883}
VOLUMES = {'redis': {'/data': 'redis-soak-data'},
           'tdengine': {'/var/lib/taos': 'tdengine-soak-data', '/var/log/taos': 'tdengine-soak-log'},
           'mqtt': {}}
OUTAGES = {'normal': (), 'redis-outage': ('redis',), 'tdengine-outage': ('tdengine',),
           'cloud-outage': ('mqtt',), 'redis-tdengine-outage': ('redis', 'tdengine'),
           'tdengine-cloud-outage': ('tdengine', 'mqtt'), 'triple-outage': tuple(PORTS)}


def require(valid, reason):
    if not valid:
        raise RuntimeError(reason)


def number(name, default, minimum=1):
    value = os.getenv(name, str(default))
    require(re.fullmatch('[0-9]{1,9}', value) and int(value) >= minimum, f'{name} 超出范围')
    return int(value)


def docker(*args):
    # 不让业务凭据进入 Docker 子进程，也不读取容器环境变量。
    env = {k: v for k, v in os.environ.items() if k in (
        'PATH', 'Path', 'HOME', 'USERPROFILE', 'SystemRoot', 'SYSTEMROOT', 'TEMP', 'TMP', 'LOCALAPPDATA')}
    result = subprocess.run(['docker', *args], cwd=ROOT, env=env, timeout=45,
                            capture_output=True, text=True, encoding='utf-8')
    require(result.returncode == 0, 'Docker 操作失败，保留现场并核对本次资源')
    return result.stdout.strip()


def check_labels(labels, project, run):
    require(labels and labels.get('com.docker.compose.project') == project
            and labels.get('io.wangbin.soak.run') == run, '资源标签与本次项目不符')


def inspect_service(run, service, identity, running=True):
    project = 'wb-soak-' + run
    require(re.fullmatch('[0-9a-f]{64}', identity), '专用容器缺失或目标不唯一')
    fmt = '[{{json .Id}},{{json .Config.Labels}},{{json .State.Status}},' \
          '{{json .HostConfig.PortBindings}},{{json .Mounts}},{{json .NetworkSettings.Ports}}]'
    actual, labels, state, bindings, mounts, ports = json.loads(
        docker('container', 'inspect', '--format', fmt, identity))
    check_labels(labels, project, run)
    require(actual == identity and labels.get('com.docker.compose.service') == service + '-soak'
            and state == ('running' if running else 'exited'), '容器身份、服务或运行态不符')
    key = str(PORTS[service]) + '/tcp'
    requested = number(f'SOAK_{service.upper()}_PORT', 0, 10240)
    require(requested <= 65535 and set(bindings) == {key} and len(bindings[key]) == 1
            and bindings[key][0]['HostIp'] == '127.0.0.1'
            and bindings[key][0]['HostPort'] == str(requested), '端口未按本轮参数独占绑定回环地址')
    expected = VOLUMES[service]
    seen = set()
    for mount in mounts:
        dest = mount['Destination']
        if mount['Type'] == 'bind':
            require(service == 'mqtt' and dest == '/mosquitto/config/mosquitto.conf'
                    and not mount['RW'], '拒绝外部数据目录挂载')
        elif dest in expected:
            name = project + '_' + expected[dest]
            require(mount['Type'] == 'volume' and mount.get('Name') == name, '数据卷归属不符')
            meta = json.loads(docker('volume', 'inspect', '--format', '{{json .Labels}}', name))
            check_labels(meta, project, run)
            seen.add(dest)
        else:
            # 镜像声明的匿名卷只允许 Docker 生成的独占卷名。
            require(mount['Type'] == 'volume' and re.fullmatch('[0-9a-f]{64}', mount['Name']),
                    '拒绝未核准的挂载')
        if mount['Type'] == 'volume':
            require(docker('ps', '-aq', '--no-trunc', '--filter', 'volume=' + mount['Name']) == identity,
                    '拒绝共享数据卷')
    require(seen == set(expected), '缺少本次专用数据卷')
    if running:
        bound = ports.get(key) or []
        require(len(bound) == 1 and bound[0]['HostIp'] == '127.0.0.1', '实际映射非唯一或非回环')
        port = int(bound[0]['HostPort'])
        require(port == requested, '实际映射偏离本轮受控端口')
        return port


def discover(run):
    require(not os.getenv('DOCKER_HOST') and not os.getenv('DOCKER_CONTEXT'), '不允许覆盖 Docker 目标')
    endpoint = docker('context', 'inspect', '--format', '{{.Endpoints.docker.Host}}')
    require(endpoint.startswith(('npipe:////./pipe/', 'unix:///')), '只允许本机 Docker')
    ids, ports = {}, {}
    for service in PORTS:
        identity = docker('ps', '-aq', '--no-trunc', '--filter', 'label=com.docker.compose.project=wb-soak-' + run,
                          '--filter', 'label=com.docker.compose.service=' + service + '-soak')
        ports[service] = inspect_service(run, service, identity)
        ids[service] = identity
    require(len(set(ports.values())) == len(PORTS), '依赖端口重复')
    return ids, ports


def samples(stream, live=False):
    # 只消费完整行的固定列；最后一列是带逗号的线程池 JSON，不按逗号拆解。
    header = stream.readline()
    if live and not header.endswith('\n'):
        return
    require(header.startswith('timestamp,elapsedMs,finalSample,submitted,succeeded,failed,rejected,'), '指标表头不匹配')
    previous = None
    for line in stream:
        if live and not line.endswith('\n'):
            return
        parts = line.split(',', 7)
        require(len(parts) == 8 and parts[2] in ('true', 'false') and line.endswith('\n'), '指标行不完整')
        stamp, elapsed, submitted = int(parts[0]), int(parts[1]), int(parts[3])
        require(stamp > 0 and elapsed >= 0 and submitted >= 0, '指标值无效')
        if previous:
            require(not previous[2] and stamp >= previous[0] and submitted >= previous[1]
                    and stamp - elapsed == previous[3], '指标时间、计数回退或终点重复')
        previous = stamp, submitted, parts[2] == 'true', stamp - elapsed
        yield previous


def wait_for_load(process, directory, start, duration, seconds, run, started):
    # run-info 在预热前已生成，只有 metrics 首样本属于测量窗口，elapsedMs 还包括预热。
    path = directory / 'metrics.csv'
    heartbeat = time.monotonic() + 60
    while process.poll() is None and not (directory / 'summary.json').exists():
        if time.monotonic() >= heartbeat:
            record_liveness(process, directory, run, started)
            heartbeat = time.monotonic() + 60
        if path.is_file():
            with path.open(encoding='utf-8') as stream:
                rows = samples(stream, live=True)
                first = next(rows, None)
                last = first
                for last in rows:
                    pass
            if first:
                now = time.time()
                end = first[0] / 1000 + duration
                require(not last[2] and now + seconds < end, '测量已结束或恢复窗口不足')
                if last[1] > 0 and last[0] - first[0] >= start * 1000:
                    require(0 <= now - last[0] / 1000 <= 10, '负载进度已过期')
                    return end
        time.sleep(1)
    raise RuntimeError('未取得本轮有效负载进度，取消故障注入')


def inject(process, run, ids, ports, targets, start, seconds, directory, revision, inputs, started):
    end = wait_for_load(process, directory, start, inputs['durationSeconds'], seconds, run, started)
    info = json.loads((directory / 'run-info.json').read_text('utf-8'))
    require(info.get('commit') == revision == source_revision() and info.get('runId')
            and all(info.get(k) == v for k, v in inputs.items())
            and not info.get('invalidReason') and not (directory / 'summary.json').exists(),
            '运行版本、参数或观测状态不符，拒绝故障注入')
    stopped, events = [], []
    try:
        for name in targets:
            require(inspect_service(run, name, ids[name]) == ports[name] and process.poll() is None
                    and time.time() + seconds < end and not (directory / 'summary.json').exists(),
                    '目标已变化或负载结束')
            stopped.append(name)
            events.append((name, 'stop-request', time.time()))
            docker('stop', '--time', '10', ids[name])
            inspect_service(run, name, ids[name], running=False)
            events.append((name, 'stopped', time.time()))
        require(time.time() + seconds < end, '停止耗时超过测量窗口')
        until = time.monotonic() + seconds
        while (remaining := until - time.monotonic()) > 0:
            require(wait_running(process, min(60, remaining)) and not (directory / 'summary.json').exists(),
                    '负载提前退出，故障时长不足')
            record_liveness(process, directory, run, started)
    finally:
        failed = []
        for name in reversed(stopped):
            try:
                inspect_service(run, name, ids[name], running=False)
                docker('start', ids[name])
                require(inspect_service(run, name, ids[name]) == ports[name], '恢复端口已变化')
                events.append((name, 'running', time.time()))
            except (RuntimeError, OSError, ValueError, subprocess.SubprocessError, KeyError, TypeError, AttributeError):
                failed.append(name)
        with (directory / 'outage.json').open('x', encoding='utf-8') as stream:
            json.dump(dict(launchId=run, runId=info['runId'], events=events, unconfirmed=failed), stream)
        require(not failed, '需人工核对恢复状态：' + ','.join(failed))


def wait_running(process, seconds):
    try:
        process.wait(timeout=seconds)
        return False
    except subprocess.TimeoutExpired:
        return True


def source_revision():
    require(not subprocess.check_output(['git', 'status', '--porcelain', '--untracked-files=normal'], cwd=ROOT),
            '存在未提交或未跟踪的变更，无法冻结运行版本')
    return subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip()


def record_liveness(process, directory, run, started):
    # 记录启动器和指标文件的独立时间，不把进程存活解释为采集仍在推进。
    metrics = directory / 'metrics.csv'
    stat = metrics.stat() if metrics.is_file() else None
    now = time.time()
    record = dict(launchId=run, launcherPid=process.pid, launchedAt=started, observedAt=now,
                  metricsUpdatedAt=stat.st_mtime if stat else None, bytes=stat.st_size if stat else None,
                  nextCheck=now + 60 if process.poll() is None else None, exitCode=process.returncode)
    with (directory / 'launcher.jsonl').open('a', encoding='utf-8') as stream:
        stream.write(json.dumps(record) + '\n')


def verify(directory, run, inputs, revision):
    xml = ROOT / 'collector-boot/target/surefire-reports' / ('TEST-' + CLASS + '.xml')
    suite = ET.parse(xml).getroot()
    cases = suite.findall('testcase')
    require(suite.get('name') == CLASS and suite.get('tests') == '1'
            and all(suite.get(k) == '0' for k in ('errors', 'failures', 'skipped'))
            and len(cases) == 1 and cases[0].get('classname') == CLASS
            and cases[0].get('name') == 'runRealEnvironmentSoak'
            and not any(c.tag not in ('system-out', 'system-err', 'properties') for c in cases[0])
            and [v.get('value') for v in suite.findall("properties/property[@name='soak.launchId']")] == [run],
            '缺少本轮唯一且未跳过的目标用例')
    info, summary = [json.loads((directory / name).read_text('utf-8'))
                     for name in ('run-info.json', 'summary.json')]
    require(info.get('commit') == revision == source_revision() and info.get('gitDirty') is False
            and info.get('runId') and info['runId'] == summary.get('runId')
            and info.get('redisNamespace') and info['redisNamespace'] == summary.get('redisNamespace')
            and info.get('tdengineDevicePrefix') and info['tdengineDevicePrefix'] == summary.get('tdengineDevicePrefix')
            and all(info.get(k) == v == summary.get(k) for k, v in inputs.items())
            and info.get('measurementValid') is True and not info.get('invalidReason')
            and summary.get('measurementValid') is True and summary.get('loadProfileValid') is True
            and not summary.get('invalidReason') and not summary.get('loadProfileInvalidReason')
            and summary['activeLoadElapsedMs'] >= inputs['durationSeconds'] * 1000,
            '负载参数不符、时长不足或观测无效')
    lifecycle = summary['lifecycle']
    require(all(info['lifecycle'][key] == lifecycle[key] for key in ('measurementStartedAt', 'measurementCompletedAt',
            'drainCompletedAt')), '生命周期记录冲突')
    begin, end, drained = (round(datetime.fromisoformat(lifecycle[k].replace('Z', '+00:00')).timestamp() * 1000)
                           for k in ('measurementStartedAt', 'measurementCompletedAt', 'drainCompletedAt'))
    with (directory / 'metrics.csv').open(encoding='utf-8') as stream:
        rows = samples(stream)
        first = next(rows, None)
        require(first and not first[2] and begin <= first[0] <= end, '缺少正式测量首样本')
        interval = info['sampleIntervalSeconds']
        require(type(interval) is int and interval > 0 and interval == summary['sampleIntervalSeconds'],
                '采样间隔未确认')
        # 只检查正式观测期；停设备和排空时间不能当作采样中断或有效测量。
        observed = first[0]
        last = None
        for last in rows:
            if last[0] <= end and not last[2]:
                require(last[0] - observed <= 2 * interval * 1000, '测量样本存在跨周期缺口，须分段复查')
                observed = last[0]
        require(end - observed <= 2 * interval * 1000 and end - begin >= inputs['durationSeconds'] * 1000,
                '测量尾段缺失或正式测量时长不足')
        require(last and end <= drained <= last[0] and last[2]
                and last[1] == summary['submitted'] > 0 and last[0] - last[3] == summary['actualElapsedMs'],
                '指标窗口、末次计数或排空记录不符')
    if OUTAGES[inputs['scenario']]:
        record = json.loads((directory / 'outage.json').read_text('utf-8'))
        targets = OUTAGES[inputs['scenario']]
        expected = [(name, action) for name in targets for action in ('stop-request', 'stopped')]
        expected.extend((name, 'running') for name in reversed(targets))
        events = record['events']
        require(record['launchId'] == run and record['runId'] == info['runId'] and not record['unconfirmed']
                and [(name, action) for name, action, _ in events] == expected
                and all(begin <= stamp * 1000 < end for _, _, stamp in events)
                and all(left[2] <= right[2] for left, right in zip(events, events[1:])),
                '故障或恢复不在本轮实际测量窗口内')
    require((directory / 'sqlite/collector.db').is_file(), '未实证专用 SQLite 初始化')


def main():
    run = os.getenv('SOAK_RUN_ID', '')
    require(re.fullmatch('[0-9a-f]{32}', run) and os.getenv('SOAK_APPROVED_RUN') == run,
            '需明确本次隔离环境运行号与独立授权；默认不连接')
    require(os.getenv('PROFILE', 'soak') == 'soak', '只接受隔离配置')
    require(not any(os.getenv(k) for k in ('REDIS_HOST', 'REDIS_PORT', 'REDIS_PASSWORD', 'TDENGINE_URL',
                'MQTT_BROKER_URL', 'SPRING_APPLICATION_JSON', 'JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS',
                'JDK_JAVA_OPTIONS', 'MAVEN_ARGS', 'MAVEN_OPTS', 'SPRING_CONFIG_LOCATION')),
            '拒绝继承旧地址、密码参数或外部配置覆盖')
    require(os.getenv('TDENGINE_USERNAME') and os.getenv('TDENGINE_PASSWORD'), '缺少专用 TDengine 环境凭据')
    scenario = os.getenv('SCENARIO', 'normal')
    require(scenario in OUTAGES, '未知故障场景')
    targets = OUTAGES[scenario]
    points, devices = number('POINTS', 10000), number('DEVICES', 0, 0)
    devices = devices or max(1, points // 1000)
    duration = number('DURATION_SECONDS', 300)
    start, outage = number('OUTAGE_START_SECONDS', 60), number('OUTAGE_DURATION_SECONDS', 120)
    mode, spread = os.getenv('INGRESS_MODE', 'runtime'), os.getenv('SPREAD_WITHIN_INTERVAL', 'true').lower()
    require(mode in ('point', 'batch', 'runtime') and spread in ('true', 'false') and devices <= points,
            '请核对入口模式、负载分布与设备数')
    if targets:
        require(mode == 'runtime', '直接注入不产生调度读取计数，不允许据此执行容量故障操作')
        require(os.getenv('SOAK_FAULT_RUN') == run and os.getenv('ALLOW_SERVICE_CONTROL') == '1'
                and start + outage < duration, '故障需本轮独立授权、显式开关及恢复窗口')
    inputs = dict(points=points, devices=devices, durationSeconds=duration, scenario=scenario,
                  ingressMode=mode, collectionIntervalMs=number('COLLECTION_INTERVAL_MS', 1000),
                  spreadWithinInterval=spread == 'true')
    revision = source_revision()
    maven = shutil.which('mvn.cmd' if os.name == 'nt' else 'mvn')
    require(maven, '找不到 Maven')
    ids, ports = discover(run)
    directory = Path(os.getenv('METRICS_OUTPUT') or ROOT / 'target' / 'soak-results' / run).absolute()
    repo = Path(os.getenv('MAVEN_REPO_LOCAL') or ROOT / '.m2-local').absolute()
    for path in (directory, repo):
        require(path.resolve() == path and not re.search(r'[&|<>^%!"\r\n]', str(path)), '目录不允许重定向或命令字符')
    directory.mkdir(mode=0o700, parents=True, exist_ok=False)
    repo.mkdir(parents=True, exist_ok=True)
    (directory / 'isolation.json').write_text(json.dumps(dict(launchId=run, commit=revision, containers=ids, ports=ports,
        requested=inputs), indent=2), encoding='utf-8')
    prefix = 'collector:soak:' + run
    database = 'soak_' + run
    # 先由应用在本次专用 TDengine 实例创建数据库，不依赖连接 URL 中已有同名库。
    url = f"jdbc:TAOS-RS://127.0.0.1:{ports['tdengine']}/"
    props = {'spring.profiles.active': 'soak', 'spring.config.location': 'optional:classpath:/isolated-soak.properties',
             'wangbin.config.persistence.mode': 'sqlite',
             'wangbin.config.sqlite.enabled': 'true', 'wangbin.config.sqlite.database-path': directory / 'sqlite/collector.db',
             'spring.data.redis.host': '127.0.0.1', 'spring.data.redis.port': ports['redis'],
             'spring.data.redis.url': f"redis://127.0.0.1:{ports['redis']}/0",
             'spring.datasource.url': url, 'spring.datasource.hikari.jdbc-url': url,
             'spring.datasource.driver-class-name': 'com.taosdata.jdbc.rs.RestfulDriver',
             'mybatis.mapper-locations': 'classpath*:mapper/storage/*.xml',
             'mybatis.configuration.map-underscore-to-camel-case': 'true',
             'telemetry.tdengine.write.mode': 'DIRECT_REST',
             'telemetry.tdengine.database': database, 'telemetry.tdengine.enabled': 'true',
             'spring.data.redis.stream.key': prefix + ':stream', 'collector.report.outbox.key-prefix': prefix + ':outbox:',
             'collector.report.mqtt.broker-url': f"tcp://127.0.0.1:{ports['mqtt']}",
             'collector.report.mqtt.client-id': 'collector-soak-' + run,
             'collector.report.mqtt.gateway-product-key': 'soak-gateway-pk',
             'collector.report.mqtt.gateway-device-name': 'soak-' + run,
             'collector.report.cloud.ack.timeout-ms': 5000, 'soak.launchId': run,
             'soak.metricsOutput': directory}
    props.update({'soak.' + key: val for key, val in inputs.items()})
    for group, segment in [('telemetry.tdengine.buffer', 'history'), ('collector.telemetry-ingress-buffer', 'entry')]:
        for suffix in ('pending', 'processing', 'dead-letter'):
            props[f'{group}.{suffix}-key'] = f'{prefix}:{segment}:{suffix}:v1'
    for key in ('core-size', 'max-size', 'queue-capacity'):
        value = number('HISTORY_' + key.upper().replace('-', '_'), 0, 0)
        if value:
            props['collector.telemetry-executors.history.' + key] = value
    # 密码仅注入子进程环境；禁止从父环境沿用生产 Spring 配置和云目标。
    env = {k: v for k, v in os.environ.items() if k.upper() in (
        'PATH', 'JAVA_HOME', 'MAVEN_HOME', 'M2_HOME', 'HOME', 'USERPROFILE', 'SYSTEMROOT', 'COMSPEC',
        'TEMP', 'TMP', 'TMPDIR', 'APPDATA', 'LOCALAPPDATA', 'PROGRAMFILES', 'PATHEXT', 'LANG', 'LC_ALL')}
    env.update(SPRING_DATASOURCE_USERNAME=os.environ['TDENGINE_USERNAME'],
               SPRING_DATASOURCE_PASSWORD=os.environ['TDENGINE_PASSWORD'], SPRING_DATA_REDIS_PASSWORD='')
    args = [maven, '-B', '-ntp', '-pl', 'collector-boot', '-am', f'-Dmaven.repo.local={repo}',
            '-Dtest=' + CLASS, '-Dsurefire.failIfNoSpecifiedTests=false']
    args.extend(f'-D{k}={v}' for k, v in props.items())
    print(f'本轮模拟负载 {run}，场景 {scenario}，设备 {devices}，点位 {points}', flush=True)
    started = time.time()
    with subprocess.Popen([*args, 'test'], env=env, cwd=ROOT) as process:
        record_liveness(process, directory, run, started)
        if targets:
            inject(process, run, ids, ports, targets, start, outage, directory, revision, inputs, started)
        while wait_running(process, 60):
            record_liveness(process, directory, run, started)
        record_liveness(process, directory, run, started)
        require(process.returncode == 0, 'Maven 未成功完成')
    require(discover(run) == (ids, ports), '运行期间依赖身份或映射改变')
    verify(directory, run, inputs, revision)
    print('已取得本次模拟负载回执，仍须逐项对账，不作现场验收结论。')


if __name__ == '__main__':
    try:
        main()
    except RuntimeError as exc:
        sys.exit(str(exc))
    except (OSError, ValueError, ET.ParseError, KeyError, TypeError, AttributeError, subprocess.SubprocessError) as exc:
        sys.exit(f'隔离或回执校验失败：{type(exc).__name__}；保留现场，核对原始记录。')
