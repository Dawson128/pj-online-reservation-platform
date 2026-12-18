"""Import successful, reviewed runner outputs from one isolated run. Run at repo root."""
import argparse
import datetime as dt
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys
import xml.etree.ElementTree as ET

HERE = Path(__file__).resolve().parent.relative_to(Path.cwd())
EVIDENCE = HERE / 'evidence'
CHECKER = Path('../test-coverage-workflow/scripts/check_coverage.py')
MAVEN = 'mvn -B -ntp -o -Pg4-scope-it verify'
AUTH = 'mvn -B -ntp -o -Pauth-it verify'
UI = 'G1_REAL_E2E=1 npm exec -- playwright test -c "$RUN/ui/playwright.config.cjs"'
WEB = 'npm run check && npm test && npm run build'
BASELINE = '4002bdfd156816cb5c15c02e77830ba127e0ad0cd846538688cce0e8f752b1e6'
DESIGN = '8d0ab77d0638b56203d92662dedb6ba2fc6569c81e57ed92b83774bdbcba4533'
RULES = 'ReservationRulesTest'
INTENT = 'ReservationIntentTest'
RACE = 'ReservationConcurrencyIT'
JDBC = 'JdbcReservationIT'
# Each entry documents only the observed unit-level outcome. The original API or
# integration assertion stays mandatory, including database side effects.
UNITS = {
    'L01_02': '同一主体和键传入不同摘要，intent 抛 IDEMPOTENCY_CONFLICT',
    'P02_01': '查询对象限定 availableOnly，保留东区、座号 12、FIXED 和 RAIL',
    'E01_02': '提前 899999 毫秒创建，EARLY 资格为 false',
    'E02_02': '签到成功后在开始后 600 秒的 LATE 资格为 false',
    'E02_03': '开始前取消后在开始后 600 秒的 LATE 资格为 false',
    'E02_04': '开始后 900 秒的 LATE 资格为 false',
    'P13_01': 'ACTIVE 和 PENDING 下 KEEP 得 KEPT，纠错标记为 false',
    'P13_02': 'ACTIVE 和 PENDING 下 CORRECT 得 CORRECTED，纠错标记为 true',
    'P14_01': '有待决申诉时直接纠正得 CORRECTED，纠错标记为 true',
    'P15_01': '两座合计占用 60 分钟，可用 120 分钟，比率 0.5',
    'P15_02': '后半小时维修时，片段统计为 30/30，比率 1',
    'P15_03': '仅有停用片段时，分子、分母为 0，比率 null',
    'P15_04': '一小时开放、无占用，分子 0，分母 60，比率 0',
    'P15_05': '重叠限制合并后扣 30 分钟，分母 30',
    'P15_06': '占用 30 秒记 0.5 分钟，分母 60，比率 0.008333',
    'P15_07': '无已发生切片时分子、分母为 0，比率 null',
    'P15_08': '已裁剪到前半小时的片段统计为 30/30，比率 1',
    'P13_18_P14_17': '审核与直接纠正的空证据均抛 400',
    'P13_19_P14_18': '审核与直接纠正的 21 项证据均抛 400',
    'P13_20_P14_19': '审核与直接纠正引用不相关预约均抛 400',
    'P13_21_P14_20': '审核与直接纠正引用不可见工单均抛 403',
    'P15_19_P17_11': '日期窗口含首尾共 31 天时校验通过',
    'P15_20_P17_12': '日期窗口含首尾共 32 天时抛 400',
}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def sha(path):
    return digest(Path(path).read_bytes())


def save(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n')


def git(*args):
    return subprocess.check_output(['git', *args]).decode().strip()


def inputs():
    files = {}
    for name in sorted(git('ls-files', '-co', '--exclude-standard', '-z').split('\0')):
        path = Path(name)
        if not path.is_file() or path.is_symlink():
            continue
        if (name.startswith(('apps/web/src/', 'apps/web/tests/', 'contracts/', 'infra/', '.github/workflows/', 'scripts/')) or name in ('.env.example','.dockerignore') or
                path.parent == HERE / 'fixtures' and path.suffix in ('.py', '.cjs') or
                path.name in ('pom.xml', 'package.json', 'package-lock.json', 'vite.config.ts') or
                path.suffix in ('.java', '.sql', '.properties') and name.startswith(('services/', 'shared/', 'db/'))):
            files[name] = sha(path)
    return files


def revision():
    return 'sha256:' + digest(json.dumps(inputs(), sort_keys=True).encode())


def runner(path, name, command, markers):
    text = path.read_text()
    require(all(m in text for m in markers), f'{name}: unsuccessful or unexpected run')
    require(not re.search(r'(?i)(?:bearer |password=|set-cookie:|x-csrf-token:)', text), 'Review sensitive log')
    dest = EVIDENCE / (name + '.txt')
    clean = text.replace(str(Path.cwd()), '<repo>').replace(str(path.parent.resolve()), '<run>')
    clean = re.sub(r'/private/tmp/g1-stage-a[.]\w+/', '<m2-home>/', clean)
    clean = '\n'.join(line.rstrip() for line in clean.splitlines()).strip()+'\n'
    clean = re.sub(r'(?<=started by )[^ ]+(?= in )', '<local>', clean)
    dest.write_text(clean)
    result = dict(artifact=str(dest), sha256=sha(dest), original_sha256=sha(path),
                  verified=False, reference_command=command)
    meta = Path(str(path) + '.meta.json')
    if not meta.is_file():
        result['note'] = '无进程元数据，仅作旁证'
        return result
    facts = json.loads(meta.read_text())
    require(facts['sha256'] == sha(path), f'Wrong log digest for {name}')
    require(dt.datetime.fromisoformat(facts['executed_at']).utcoffset() is not None, 'Timezone required')
    require(type(facts['exit_code']) is int and facts['command'].strip(), 'Missing actual command or exit')
    require(not re.search(r'(?i)(?:bearer |password=|token=|secret=)', facts['command']), 'Sensitive command')
    result.update({k:facts[k] for k in ('executed_at','exit_code','command','revision','after')})
    result['command'] = re.sub(r'/private/tmp/g1-stage-a[.]\w+/', '${TOOLCHAIN}/', result['command'])
    result.update(verified=facts['revision']==facts['after']==revision(), metadata_sha256=sha(meta))
    if not result['verified']:
        result['note'] = '前后版本或当前工作树不一致，仅作旁证'
    return result


# Partial observations must never qualify the non-unit layer, even when a runner
# prints PASS, a @DisplayName includes the case ID or an archive is re-imported.
INCOMPLETE = {
    'P13-21': '已验证随机工单引用 403，尚缺真实存在但无权读取的维修工单对照',
    'P14-20': '已验证随机工单引用 403，尚缺真实存在但无权读取的维修工单对照',
    'P14-01': 'HTTP 只读到终态，缺同事务证据，需同时检查提交与回滚',
    'MAIL-08': 'G6 使用合成事件与投递替身，缺 P06 原始事件、投递尝试和收件箱对照',
    'L02-03': '服务层直接结算未经过 G4 协调器，缺定位后另一会话签到再由 DUE 重读的链路',
    **dict.fromkeys(('L02-04', 'L02-05', 'L02-06', 'L02-07'),
                    '直接调用 G1 CANCEL，缺 G4 协调器 CHECKIN/DUE 定位不符与事务回滚证据'),
    **dict.fromkeys(('L03-05', 'L03-09', 'L03-10', 'L03-11', 'L03-12', 'L03-13', 'L03-14'),
                    'G1 直调构造了维修影响，缺 G4 协调器实际维护、结算与来源核对'),
    'L06-05': '直调用 SYSTEM_REPAIR 整室查目标，缺 G4 协调器 USER(room:manage) 单座分页证据',
    'L08-03': '直接读意图得到冲突，未通过 G4 协调器及实际 P03 验证 25 小时后重放',
    'L08-04': '仅直调 G1 的主体隔离查询，缺 G4 协调器按 V 身份预查的证据',
    **dict.fromkeys(('E01-02', 'E02-02', 'E02-03', 'E02-04'),
                    '只核对扫描时点，缺任务与队列均完成两轮后连续 60 秒无对应事件的证据'),
}


# Frozen, reviewed PostgreSQL fixtures. A parameterized testcase is selected
# by the exact Failsafe name, including row index, never by @DisplayName alone.
CHECKIN = 'ReservationCheckinIT'
MAINT = 'ReservationMaintenanceIT'
REMINDER = 'ReservationReminderIT'
REPLAY = 'ReservationReplayIT'
STATS = 'ReservationStatisticsIT'
IT_SOURCES = {
    CHECKIN: '8117e2dedf9a711474a8b7f6af6b8f67de223461c195bdba8352f8cee5964c36',
    MAINT: '9a61af04adf4d2b8648806f73259a77eb79b6f91dbccf3fa0a0ab7a93eb7ddd7',
    REMINDER: '02d9102f7c23b31504c151931a35edb04cc3b68d0cb6bbb49a0b24cd6807d22e',
    REPLAY: '383a4c37a21802fe9808c249084bbca19bdaf380fdb98094248dbb97746a5104',
    STATS: '92af5cc488c30902e7151a9b81f8c82772093650c9d32d6623090b3d4807d3cd',
}
DATABASE_SHA = '4b174ac1a717b477e20a97fd4a7628ad4d8b969bf40ba4b91d148dcb1c515ce6'
IT_METHODS = {
    'P07-09': (CHECKIN, 'cooldownEndsFiveMinutesAfterFifthFailure'),
    'DUE-05': (CHECKIN, 'oldDueSnapshotDoesNotOverrideCheckInAndRetrySettlesAtEnd'),
    'E03-03': (CHECKIN, 'delayedCompetingScannersReleaseOnceAtDeadline'),
    'DUE-06': (MAINT, 'lastMillisecondCancellationSurvivesMaintenanceAndScan'),
    'DUE-07': (MAINT, 'firstMaintenanceSourceSurvivesAnotherRestrictionAndUserAttempt'),
    'E03-01': (MAINT, 'lastMillisecondCancellationSurvivesMaintenanceAndScan'),
    'E03-02': (MAINT, 'firstMaintenanceSourceSurvivesAnotherRestrictionAndUserAttempt'),
    'P15-01': (STATS, 'checkedSeatAndEmptySeatOnSeparateHistoryPages'),
    'P15-02': (STATS, 'maintenancePreservesUsedMinutes(String, int, String)[1]'),
    'P15-03': (STATS, 'closedDayStillHasRow'),
    'P15-04': (STATS, 'currentDisabledRoomStillHasHistoricalOpening'),
    'P15-05': (STATS, 'overlappingRestrictionsAcrossPagesCountOnlyOnce'),
    'P15-06': (STATS, 'maintenancePreservesUsedMinutes(String, int, String)[2]'),
    'P15-07': (STATS, 'futureDayHasOnlyCounts'),
    'P15-08': (STATS, 'currentDayTruncatedAtSnapshotTime'),
    'P15-09': (STATS, 'correctedAndActiveViolationsRemainSeparate'),
    'P15-11': (STATS, 'failedSecondSlicePageCannotReturnPartialUsage'),
    'P15-12': (STATS, 'failedSecondDirectoryPageCannotReturnPartialCount'),
}


# New suites have their own reviewed fixture and exact, versioned allowlists.
EXT_CLASSES = {
    "ReservationChangesIT": "3493780a4991f580ccad6bec0951d0feac75494b8209cba2e19fe7b372d8ff94",
    "ReservationDeadlineIT": "6587dc3d35908f98ba2482d48197507b3eb0dfe435fc9eaa6f4696db43eda541",
    "ReservationJointIT": "050a037f7d71fc3ac26ffe218ba99b5ac850f0aa50197aeb3e4e592bf69b354c",
    "ReservationOrderingIT": "5a65158a170f7eb42ecf9333d85e20692705ca3bd2b69632c65f9ed42e9aece0",
    "ReservationRepairIT": "5616aaef9f7d8a48f88c278aadb006219afbd5595dc506e8e5cbbe958ef091dd",
    "ReservationRotationIT": "efe724451b9a8e28a9be07faa443f99795529a181aec8ff10c71c8ce86092a31",
    "ReservationScanIT": "58621005c3fdba8bda473b9395f81cef257aa0afe808510e83d1011b2d4d8a8e",
    "ReservationScopeIT": "59c716cd69f4a47a4206d02739e62ad3115b8e47cb7a69f9465eb26faad93277"
}
SCENARIO_SHA = '01adc46f216a6f4a8ecb93139802b1c2cd73a16e8b4010d433f159699ae378c5'
FIXTURE_SHA = 'c8fe1cae2af2cb6dfb7ac48d560bd1e1c9ba60a45a81624b5854bcc416c7d4d4'
ARCH_SHA = '8278b5b96b487f2f99a3ea4dec4e4efcd5fed93326c61cccb9ddf8b8b0a1d4c5'
ARCH_REVISION = 'sha256:10cc01645e0468e2d88802da0029eef0154b968ca6c4146ee580edfbd84c3fb4'


def frozen(name, expected):
    path = HERE/name
    require(sha(path) == expected, 'Re-review binding manifest: ' + name)
    return json.loads(path.read_text())


ADDED = frozen('it-full.json', 'cc066275c92be0051759b0dbf7497c42fe534ad4341ccd887210978d10216046')
BATCHES = frozen('suite-map.json', 'cee32de325bcb7d104e066f550e0b9a3a025bb769d623c14e16fe201bd9acc21')
BLOCKED = {
    'P15-27': 'R L283 需要历史开放时间。T L288、292 只返回日统计和房间目录，L478 为服务内切片，当前页面无法回查原开放区间。见 open.txt。',
    'P03-06': '未提供 G2 待批流程。pending.txt 仅验证合成待批前置和 G1 真实提交。',
    **dict.fromkeys(['P13-21','P14-20','P13-23','P14-22'],
                    '未提供 G3 工单。review_races.txt 的 G4 维修来源只作为边界对照。'),
    'OPS-02': '本地运行页四组件版本不可用，无可比对部署清单或受权的依赖就绪结果，见 ops_full_probe.txt。',
    'OPS-03': '八个模拟日的加密备份、七份轮换和恢复通过，缺实际连续八日调度记录。',
    'OPS-04': '仅验证本组清理与失效密钥。缺跨组全平台清除、匿名汇总复核及真实销毁回执。'
}


def fixture_digest():
    return digest(json.dumps({p.name:sha(p) for p in sorted((HERE/'fixtures').iterdir())
                   if p.suffix in ('.py','.cjs')}, sort_keys=True).encode())


def batch_locator(label, key):
    script = {'window': 'reminder_window.py', 'api_matrix_operations': 'operations_probe.py',
              'mail_full_retry': 'retry_probe.py'}.get(label, f'fixtures/{label}.py')
    return script + ' PASS ' + key


def check_batch(key, label, runs, revision):
    require(key in BATCHES[label] and fixture_digest() == FIXTURE_SHA, 'Unreviewed evidence for ' + key)
    def lines(name):
        item = runs[name]
        args = ' faults' if name == 'mail_full_ops' else ''
        command = 'python3 -Bu "$D/fixtures/' + name + '.py"' + args
        if name == 'mail_full_retry':
            command = 'python3 -Bu "$D/retry_probe.py"'
            probe = HERE/'retry_probe.py'
            header = Path(item['artifact']).read_text().splitlines()[:2]
            require(sha(probe)=='9ae0b79b9d903a824bd148638bec054449728898a7da60d431dc2b42641f060e'
                    and header == ['retry probe '+sha(probe),
                                   'mail_full_retry.py '+sha(HERE/'fixtures/mail_full_retry.py')],
                    'Unverified SMTP retry observation')
        if name == 'api_matrix_operations':
            command = 'python3 -Bu "$D/operations_probe.py"'
            probe = HERE/'operations_probe.py'
            text = Path(item['artifact']).read_text()
            require(sha(probe)=='8e389ca81234ce178568538cd34b38d935020a5587c8c1df05bb02046cf5eb10'
                    and 'operations probe '+sha(probe) in text
                    and 'CHECK room denial delivered before metrics ' in text,
                    'Unverified scoped operation denial')
        require(item['command'].strip() == command and
                item['verified'] and item['exit_code'] == 0 and
                item['revision'] == item['after'] == revision and sha(item['artifact']) == item['sha256'],
                'Missing same-version success: ' + name)
        return Path(item['artifact']).read_text().splitlines()
    if label == 'window':
        window = runs['window']
        output = Path(window['artifact']).read_text().splitlines()
        probe = HERE/'reminder_window.py'
        require(sha(probe)=='edc35b57585317819e02b6315fa3698280b3de9d3fc9f3287ca740f19c66349d'
                and 'window probe '+sha(probe) in output
                and window['command']=='python3 -Bu "$D/reminder_window.py"'
                and window['verified'] and window['exit_code']==0 and window['revision']==window['after']==revision
                and sha(window['artifact'])==window['sha256']
                and 'CHECK window simulated +7 accepted +60 accepted +60.001 refused' in output
                and output.count('PASS ' + key)==1, 'Missing full SLA run for '+key)
        rows = output
    else:
        rows = lines(label)
    if key == 'BUDGET-01':
        samples = [row.split() for row in rows if row.startswith('BUDGET tick ')]
        require([int(row[2]) for row in samples] == list(range(91)) and
                all(len(row) == 9 and row[8] in ('0', '1') for row in samples) and
                len({row[5] for row in samples}) == 1 and samples[-1][8] == '1',
                'Incomplete 90-second reminder observation')
    if key in ('P13-02', 'P14-01'):
        require('CHECK ' + key[:3] + ' duplicate evidence conflicts on same key' in rows,
                'Missing repeated evidence digest check')
    if key in ('P07-26','P07-30'):
        require('CHECK P07 roomCode field length 7 and 9' in rows and
                'CHECK P07 code points 7 invalid, 8 wrong' in rows, 'Missing code point boundary')
    if key in ('UI-10', 'UI-28'):
        prefix = 'CHECK ' + key + (' width ' if key == 'UI-28' else ' ')
        require(all(sum(row.startswith(prefix + width + ' ') for row in rows) == 1
                    for width in ('1280', '390')), 'Missing browser width ' + key)
    require(sum(row.split()[:2] == ['PASS',key] for row in rows)==1, 'Missing unique PASS ' + key)
    if key == 'UI-10':
        require(all('CHECK local checkin deadline and Unicode ' + width in rows
                    for width in ('1280', '390')), 'No deadline evidence')
    if key == 'UI-28':
        require(rows.count('CHECK correction reason retained after focus') == 2, 'Missing correction focus')
    if key=='L05-01':
        frames=[row.split()[-1] for row in rows if row.startswith('CHECK cancellation snapshot ')]
        require(len(frames)==3 and len(set(frames))==1 and
                any(row.startswith('CHECK original cancellation ') and 'source version 2' in row for row in rows),
                'Original business decision changed')
    if key=='L05-03':
        require('CHECK blocked UPDATE beyond both authorization lifetimes; recovery succeeded once' in rows,
                'Missing recovery lock proof')
    if key=='P14-03':
        require('CHECK release-only claim never activated, no correction source' in rows,
                'Missing release-only negative control')
    if key=='P14-24':
        require('CHECK readable violation, correction scope in the other room only' in rows,
                'Missing visible but inaccessible action')
    if key in ('I01-05','I01-06'):
        require('CHECK I01-05 I01-06 EARLY' in lines('eligibility'), 'Missing early suppression proof')
    if key == 'E03-04':
        require('CHECK E03-04 NO_SHOW' in rows and 'CHECK E03-04 USER SYSTEM' in lines('supplement'),
                'Incomplete cancellation matrix')
    if key == 'MAIL-13':
        snapshots = [row.split() for row in rows if row.startswith('manual progress ')]
        require(len(snapshots)==301 and all(len(t)==9 and int(t[2])==n and abs(float(t[3])-n)<1
                    and t[8] in ('0','1') and int(t[7])<=3 for n,t in enumerate(snapshots))
                and len({(t[4],t[5]) for t in snapshots})==1
                and snapshots[-1][6:]==['SENT','3','1'], 'Manual retry not observed through 300 s')
        sent = next(n for n,t in enumerate(snapshots) if t[6:]==['SENT','3','1'])
        require(all(t[6:]==['SENT','3','1'] for t in snapshots[sent:]), 'Unexpected change after delivery')
    if key == 'P14-24':
        require(any(row.startswith('CHECK scoped P14 denial visible only in target room ') for row in rows),
                'Missing room-scoped P14 access audit')
    if key == 'L05-07':
        require(any(row.startswith('CHECK recovery denial target room ') for row in rows),
                'Missing room-scoped recovery denial')
    if key == 'E03-04':
        require('CHECK repair release max bigint and 1000 code points; overflow and controls rejected'
                in lines('supplement'), 'Repair release boundary not checked')
    if key in ('MAIL-11','MAIL-12'):
        samples = [row.split() for row in rows if row.startswith('observe ')]
        require(len(samples)==371 and all(len(t)==8 and int(t[1])==n and abs(float(t[2])-n)<1
                and t[3:5]==['SMTP=451','received=0'] for n,t in enumerate(samples)),
                'Incomplete SMTP observation')
    if key == 'OPS-01':
        # Both producers write unbuffered to the same descriptor. A complete
        # fault-monitor line may interrupt print('OPS', ...) between arguments.
        # Remove only that known, newline-terminated message in memory.
        stream = '\n'.join(rows)
        stream = re.sub(r'(?m)^(OPS(?: [0-9]+)? ?)no notification or mail [0-9a-f-]{36} [0-9]+\n',
                        r'\1', stream)
        observed = {}
        for row in stream.splitlines():
            if not row.startswith('OPS'):
                continue
            fields = row.split()
            require(len(fields)==14 and fields[0]=='OPS' and fields[-2]=='mail' and
                    fields[-1] in ('0','1') and re.fullmatch(r'[a-f0-9-]{36}',fields[3]) and
                    fields[4] in ('False','True') and fields[2].replace('.','',1).isdigit()
                    and abs(float(fields[2])-int(fields[1]))<1,
                    'Malformed recovery observation')
            observed.setdefault(fields[3],[]).append(int(fields[1]))
        require(len(observed)==2 and all(ticks==list(range(301)) for ticks in observed.values()),
                'Incomplete recovery observation')
    if key == 'P07-31':
        require(all(v in rows for v in ['original exit 0','mutant exit 1','restored exit 0']) and
                any('[4]' in v and 'CANCELLED_NO_SHOW' in v and 'CHECKED_IN' in v for v in rows),
                'Missing negative control')


def check_added(key, run, log):
    require(run['locator'] == ' + '.join(ADDED[key]), 'Unexpected expanded method binding')
    require(run['method_index'] == str(EVIDENCE/'junit.json'), 'Unexpected JUnit index')
    index = json.loads((EVIDENCE/'junit.json').read_text())
    for locator in ADDED[key]:
        cls, method = locator.split('#')
        check_method(index[cls], cls, method, log)
        require(index[cls]['xml_sha256'] == run['xml_sha256'], 'Wrong parameter suite')


def check_method(suite, cls, method, log):
    source = Path(suite['file'])
    package = source.read_text().split('package ', 1)[1].split(';', 1)[0]
    qualified = package + '.' + cls
    symbol = method.split('(')[0]
    matches = [m for m in suite['methods'] if m['name'] == method and m['classname'] == qualified]
    require(source.name == cls + '.java' and sha(source) == suite['sha256'] and
            'void ' + symbol + '(' in source.read_text() and len(matches) == 1,
            f'JUnit method mismatch: {cls}#{method}')
    require(re.fullmatch('[0-9a-f]{64}', suite['xml_sha256']), 'Missing JUnit XML digest')
    summary = f"Tests run: {len(suite['methods'])}, Failures: 0, Errors: 0, Skipped: 0,"
    require(any(summary in line and line.endswith(' -- in ' + qualified) for line in log.splitlines()),
            'Missing successful JUnit suite: ' + qualified)
    if cls in EXT_CLASSES:
        require(sha(source.with_name('ReservationScenario.java')) == SCENARIO_SHA and
                sha(source) == EXT_CLASSES[cls], 'Review changed coordinator suite')
    if cls in IT_SOURCES:
        fixture = source.parent.parent / 'application/ReservationDatabase.java'
        require(sha(fixture) == DATABASE_SHA and suite['sha256'] == IT_SOURCES[cls],
                'Review changed integration fixture: ' + cls)


def methods(log, files):
    result = {}
    text = log.read_text()
    meta = json.loads(Path(str(log) + '.meta.json').read_text())
    started = dt.datetime.fromisoformat(meta['executed_at']).timestamp()
    require(meta['command'] == MAVEN and meta['exit_code'] == 0 and meta['sha256'] == sha(log),
            'Require an identified successful Maven invocation')
    for cls in (RULES, INTENT, RACE, JDBC, *IT_SOURCES, *EXT_CLASSES, 'OperationScanIT'):
        source, = [p for p in files if p.endswith('/' + cls + '.java')]
        folder = 'failsafe' if cls.endswith('IT') else 'surefire'
        xml, = Path(f'services/reservation/target/{folder}-reports').glob('TEST-*.' + cls + '.xml')
        suite = ET.parse(xml).getroot()
        cases = suite.findall('testcase')
        count = len(cases)
        require(suite.get('tests') == str(count) and
                all(suite.get(field) == '0' for field in ('errors', 'skipped', 'failures')) and
                all(t.get('classname') == suite.get('name') for t in cases),
                f'Invalid suite totals or testcase class: {cls}')
        success = f'Tests run: {count}, Failures: 0, Errors: 0, Skipped: 0,'
        require(any(success in line and line.endswith(' -- in ' + suite.get('name'))
                    for line in text.splitlines()), f'No successful {cls} in {log}')
        require(count and all(not any(t.find(tag) is not None for tag in ('failure','skipped','error','flakyFailure','flakyError','rerunFailure','rerunError'))
                              for t in cases), f'Nonpassing {cls}')
        require(started <= xml.stat().st_mtime <= log.stat().st_mtime + 1,
                f'{cls}: XML belongs to another invocation. Run g4-scope-it last.')
        result[cls] = dict(file=source, sha256=files[source], xml_sha256=sha(xml),
                           methods=[t.attrib for t in cases])
    save(EVIDENCE / 'junit.json', result)
    return result



# Approved scopes come from reviewing these specific scripts. A log line alone
# cannot expand that scope. Keep stale or partially observed results unbound.
FLOW_SHA = '4b90c8c4a38d02e6f1d895a563f6da547bbf500a64536bb4db98401db2182c1a'
REVIEWS_SHA = 'f8acec82355c6b4abfee38e810b6b3f5e675911b51970504d5d34bc2da585522'
SCALE_INPUTS = {
    'flow.py': FLOW_SHA,
    'scale.py': '9f5d1b36052905d5b3b870e55ec554c8c203588a3c16141f1df6ed757eb47484',
    'scale.sql': '2cda1ddf88da41a77ad4ec76421a2ebf22416b556dc1d2a0c4572c5a20409135',
}
SCALE_DATES = 'PASS 103 rooms, two independent page lists, future counts, 31 and 32 days'
SCALE_SEATS = 'PASS combined sockets and area, six invalid periods and four-hour snapshot'
SCALE_CASES = {
    **{f'TC-{key}-api': SCALE_DATES for key in ('P15-17', 'P15-19', 'P15-20', 'P17-09', 'P17-12')},
    'TC-P02-01-integration': SCALE_SEATS,
    'TC-P02-03-api': SCALE_SEATS,
    'TC-P03-28-api': SCALE_SEATS,
}


def check_scale(case, run, log):
    marker = SCALE_CASES[case['id']]
    require(run['fixture_hashes'] == SCALE_INPUTS and run['locator'] == 'fixtures/scale.py ' + marker and
            log.splitlines().count(marker) == 1, 'Scale scenario mismatch')
    for name, digest_value in SCALE_INPUTS.items():
        path = Path('infra/test/g1/scale.sql') if name == 'scale.sql' else HERE/'fixtures'/name
        require(sha(path) == digest_value and
                log.splitlines().count(name + ' ' + digest_value) == 1, 'Scale script changed: ' + name)


# Each G1-UI test runs once per viewport. KEEP specifically runs at 1280.
UI_TESTS = {
    'UI-30': ('02', 'status: 503', '原键重试', 'expect(verified.status()).toBe(200)', 'toHaveValue(decisionReason)', 'expect(actions).toHaveLength(2)', 'expect(actions[1]).toEqual(actions[0])', 'decisionReason,'),
    'UI-31': ('06', 'route.abort', '暂时无法核实登录状态', '重新连接', 'expect(attempts).toHaveLength(1)', 'expect(attempts[1]).toEqual(attempts[0])', 'dataFrom(detail, 200)'),
    'UI-01': ('01', "name: '取消预约' })).toHaveCount(0)", 'setFixedTime(Date.now())', 'expect(detail).toContainText(data.roomName)', 'expect(record).toContainText(data.seatCode)'),
    'UI-04': ('05', 'page.route(rulesUrl', "new Event('visibilitychange')", 'expect(failed.status()).toBe(503)',
              "expect(page.getByRole('button', { name: '查询空间与座位', includeHidden: true })).toBeDisabled()", 'expect(submit).toBeDisabled()',
              "expect(confirmation).toContainText(seatCode + ' 座')", "submit.dispatchEvent('click')",
              'expect(recovered.status()).toBe(200)', 'expect(submit).toBeEnabled()', 'expect(createAttempts).toBe(0)'),
    'UI-05': ('03', "'statistics/rooms', filters", "'statistics', filters", "view: 'MANAGED'", "occupancyRate: null", "dataFrom(detail, 200)", "分母为零时不适用"),
    'UI-06': ('02', 'checkinDeadline: reservation.checkinDeadline', 'getByText(originalDeadline', 'reservation.id).toBe(reservationId)'),
    'UI-07': ('02', 'toHaveValue(decisionReason)', 'expect(actions[1]).toEqual(actions[0])', "width === 1280 ? 'KEEP'", "status: expectedStatus, decisionReason", 'expect(appeal).toContainText(decisionReason)', "预约 · "),
    'UI-09': ('06', '暂时无法核实登录状态', '重新连接', 'button.click()', 'route.abort', '结果尚未确认', 'expect(attempts[1]).toEqual(attempts[0])', 'dataFrom(detail, 200)'),
    'UI-11': ('11', '401', '/login?reason=expired', '退出'),
    'UI-12': ('12', '403', '授权可能已变化', 'hasText: scenario.message'),
    'UI-13': ('13', '404', '记录不存在或当前不可见', 'hasText: scenario.message'),
    'UI-14': ('14', '409', 'refreshSeats', 'hasText: scenario.message'),
    'UI-15': ('15', '422', 'start · 必须为整点', 'hasText: scenario.message'),
    'UI-16': ('16', '503', 'expect(attempts[1]).toEqual(attempts[0])', '结果尚未确认'),
    'UI-17': ('05', 'dataFrom(seats, 200)', 'items: [], total: 0', '无可预约座位',
              'expect(networkError).toHaveCount(0)', "route.abort('internetdisconnected')",
              'expect(networkError).toBeVisible()', 'dataFrom(retried, 200)', 'await area.clear()',
              'await lookup.click()', 'expect(seat).toBeVisible()'),
    'UI-23': ('01', 'expect(hidden.status()).toBe(404)', 'expect(detail).toHaveCount(0)', '记录不存在或当前不可见'),
    'UI-24': ('02', 'expect(hidden.status()).toBe(404)', 'expect(appeal).toHaveCount(0)', '记录不存在或当前不可见'),
    'UI-26': ('04', 'expect(matches).toBe(true)', "expect(current.date).toBe(today())", 'no-store', '没有展示教室签到码的权限', 'expect(denied.status()).toBe(404)'),
    'UI-27': ('03', 'expect(denied.status()).toBe(403)', '权限', 'toHaveCount(0)'),
}


def ui_matches(key, log):
    spec = Path('apps/web/tests/g1-real.spec.ts').read_text()
    number, *checks = UI_TESTS[key]
    marker = 'G1-UI-' + number
    body = spec.partition("test('" + marker)[2].split("test('G1-UI-")[0]
    if number in ('11', '12', '13', '14', '15', '16'):
        body = spec.partition('for (const scenario of [')[2]
        if "id: '" + number + "'" not in body:
            return False
    if number == '05' and (body.count('expect(submit).toBeEnabled()') != 2 or
                            body.count('expect(networkError).toHaveCount(0)') != 2):
        return False
    if number == '05':
        # The previous UI-05 exercised a different flow under the same ID.
        marker = re.escape(marker + body.split("'", 1)[0])
    if number == '06' and body.count('button.click()') != 2:
        return False
    return (all(check in body for check in checks) and
            all(len(re.findall(r'✓[^\n]*g1-real[.]spec[.]ts:[^\n]*\b' + width +
                               r'px [^\n]*' + marker + r'\b', log)) == 1 for width in ('390', '1280')))


# The allowlist describes the reviewed assertions of each script, not all log
# markers. Reject markers injected into the wrong stream or never reviewed.
HTTP_CASES = {
    'flow': {
        'P03-16', 'P06-08', 'P03-15', 'P06-07', 'P07-13', 'P08-02',
        'P01-05', 'P01-06', 'P01-08', 'P01-09', 'P01-10', 'P01-15',
        'P02-05', 'P02-09', 'P02-10', 'P02-11', 'P02-17',
        'P03-01', 'P03-02', 'P03-03', 'P03-08', 'P03-13', 'P03-14', 'P03-17',
        'P04-03', 'P04-05', 'P04-06', 'P04-07', 'P04-11', 'P05-02', 'P05-06',
        'P06-03', 'P06-05', 'P06-06', 'P06-12', 'P06-17', 'P07-11', 'P07-12', 'P07-18',
        'P08-01', 'P08-07', 'P09-04', 'P09-05', 'P09-06', 'P09-10',
        'P11-02', 'P11-04', 'P11-05', 'P11-06', 'P11-10',
        'P15-14', 'P15-15', 'P15-16', 'P15-22', 'P16-05', 'P17-06', 'P17-07', 'P17-08', 'P17-14',
    },
    'reviews': {
        'P10-11', 'P13-09', 'P14-08', 'P10-10', 'P13-08', 'P14-07',
        'P10-01', 'P10-02', 'P10-04', 'P10-08', 'P10-09', 'P10-12',
        'P10-14', 'P10-15', 'P10-16', 'P10-17', 'P10-18', 'P12-01', 'P12-02', 'P12-04',
        'P13-01', 'P13-04', 'P13-06', 'P13-07', 'P13-10', 'P13-13', 'P13-14',
        'P13-15', 'P13-16', 'P13-17', 'P13-18', 'P13-19', 'P13-20',
        'P14-02', 'P14-05', 'P14-06', 'P14-09', 'P14-12', 'P14-13', 'P14-14',
        'P14-16', 'P14-17', 'P14-18', 'P14-19',
    },
}


def http_matches(key, label, log):
    if key in INCOMPLETE or key not in HTTP_CASES.get(label, ()):
        return False
    lines = log.splitlines()
    if sha(HERE/'fixtures/flow.py') != FLOW_SHA or lines.count('flow.py ' + FLOW_SHA) != 1:
        return False
    if label == 'reviews' and (sha(HERE/'fixtures/reviews.py') != REVIEWS_SHA or
                               lines.count('reviews.py ' + REVIEWS_SHA) != 1):
        return False
    if key == "P01-05" and "CHECK Shanghai 23:00 to next day 07:00 on every room" not in lines:
        return False
    if key == "P08-02" and "CHECK hidden display code absent in headers, raw body and decoded fields" not in lines:
        return False
    effects = {"P03-16":"replay create","P06-08":"replay cancel","P10-11":"replay appeals",
               "P13-09":"replay decision","P14-08":"replay correct","P03-15":"csrf create",
               "P06-07":"csrf cancel","P07-13":"csrf check-in","P10-10":"csrf appeals",
               "P13-08":"csrf decision","P14-07":"csrf correct"}
    if key in effects:
        snapshot=sha(Path("infra/test/g1/snapshot.sql"))
        if snapshot!="307286a409e482dd401c863297e972daa1c0d88a63ac2d10379267df7a86f872" or "CHECK unchanged "+effects[key]+" "+snapshot not in lines:
            return False
    return lines.count('PASS ' + key) == 1


def validate_design(inv, cov):
    core = [inv[k] for k in ('requirements', 'obligations', 'dimension_decisions')]
    require(digest(json.dumps(core, sort_keys=True).encode()) == BASELINE, 'Baseline modified')
    for source in inv['sources']:
        require(sha(source['path']) == source['sha256'], 'Re-review changed source ' + source['path'])
    for doc in (inv, cov):
        review = doc['review']
        require(sha(review['artifact']) == review['sha256'], 'Review record changed')
    # The design snapshot also covers the exact primary case steps and assertions.
    design = [{k: v for k, v in c.items() if k not in ('status', 'reason', 'execution')}
              for c in cov['cases'] if c['layer'] != 'unit']
    require(digest(json.dumps(design, sort_keys=True).encode()) == DESIGN, 'Re-review changed test cases')
    expected = {('O-' + c['id'][3:].rsplit('-', 1)[0], c['id'], tuple(a['id'] for a in c['assertions']))
                for c in cov['cases']}
    actual = {(m['obligation_id'], m['case_id'], tuple(m['assertion_ids'])) for m in cov['mappings']}
    require(expected == actual, 'Unexpected case mapping')


G6_METHOD = 'NotificationPostgresIT#G6_POSTGRES_concurrentReceiptBudgetCrashRecoveryAndManualRetry'


def check_g6(run, deadline):
    probe=HERE/'mail_deadline.py'
    observed=Path(deadline['artifact']).read_text()
    require(sha(probe)=='88f1fecb1726edd9de3326e8f95e23c41f16527b6511c6b8938024fee0dfbd6d' and
            deadline['command']=='python3 -B "$D/mail_deadline.py"' and
            deadline['verified'] and deadline['exit_code']==0 and
            deadline['revision']==deadline['after']==run['revision'] and
            sha(deadline['artifact'])==deadline['sha256'] and 'probe '+sha(probe) in observed and
            'worker '+sha(next(Path('services/maintenance').rglob('NotificationWorker.java'))) in observed and
            'test sha256 b2f34342f27cd3a270d5fee6cea664ebe92547450b2bca6a85c44f1a3440f016' in observed and
            all('MAIL-15 before recovery '+kind+' BLOCKED visible, attempts=3 delay=900 event=' in observed
                for kind in ('DATA','UNKNOWN')) and 'BUILD SUCCESS' in observed,
            'No direct observation of route blocking within deadline')
    log = Path(run['artifact']).read_text()
    require(sha(Path('services/maintenance/modules/g6/src/test/java/cn/edu/campus/maintenance/g6/NotificationPostgresIT.java')) == 'b2f34342f27cd3a270d5fee6cea664ebe92547450b2bca6a85c44f1a3440f016' and
            run['command']=='mvn -B -ntp -o -pl services/maintenance -am -Dtest=NotificationPostgresIT -Dsurefire.failIfNoSpecifiedTests=false test'
            and run['verified'] and run['exit_code']==0 and run['revision']==run['after']==revision()
            and 'MAIL-15 verified 2 visible BLOCKED routes at +360s, deadlines retained' in log
            and log.splitlines().count('PASS MAIL-15')==1 and 'BUILD SUCCESS' in log
            and 'Tests run: 1, Failures: 0, Errors: 0, Skipped: 0' in log, 'Missing G6 recovery evidence')


def check_extra(key, runs, revision):
    label = 'identity' if key == 'UI-32' else 'ui_full_run'
    item = runs[label]
    rows = Path(item['artifact']).read_text().splitlines()
    require(item['verified'] and item['exit_code']==0 and item['revision']==item['after']==revision
            and sha(item['artifact'])==item['sha256'], 'Unverified ' + key)
    if key == 'UI-29':
        check_batch('UI-10', label, runs, revision)
        detail = runs['cutoff']
        output = Path(detail['artifact']).read_text().splitlines()
        script = HERE/'cutoff_probe.py'
        require(sha(script)=='a912ac3fb24ceda697aa34ee8cf46e86d9a3459d21374393a51ac58b8be7b13d'
                and detail['verified'] and detail['exit_code']==0 and detail['revision']==detail['after']==revision
                and detail['command']=='python3 -Bu "$D/cutoff_probe.py"'
                and sha(detail['artifact'])==detail['sha256'] and 'cutoff probe '+sha(script) in output
                and 'source '+sha(HERE/'fixtures/ui_full.cjs') in output and output.count('PASS UI-29')==1
                and all(output.count('CHECK deadline '+w+' 0 disabled -1 enabled +1 disabled')==1
                        for w in ('1280','390')), 'Missing adjacent cutoff checks')
    else:
        probe = HERE/'identity_probe.cjs'
        require(key=='UI-32' and item['command']=='node "$D/identity_probe.cjs"'
                and sha(probe)=='05cfc9dbf8b6b329ca7ff960052c4e77bb9ea38ec3744626adbcc40c41414e22'
                and 'identity probe '+sha(probe) in rows and rows.count('PASS UI-32')==1 and
                all(rows.count('CHECK switched identity '+w+' writes=1 old form absent')==1
                    for w in ('390','1280')), 'Missing principal change evidence')
    return dict(item, result='passed', environment='本地 HTTPS，真实会话，1280 和 390 像素，受控时钟或 503',
                locator='fixtures/ui_full.cjs CHECK local checkin deadline and Unicode'
                        if key=='UI-29' else 'identity_probe.cjs PASS UI-32')


def verify():
    snapshot = json.loads((EVIDENCE/'inputs.json').read_text())
    require(snapshot['files'] == inputs(), 'Working tree changed. Re-run affected tests.')
    require(snapshot['revision'] == 'sha256:' + digest(json.dumps(snapshot['files'], sort_keys=True).encode()),
            'Candidate revision does not match contents')
    cov = json.loads((HERE/'coverage.json').read_text())
    require(cov['revision'] == snapshot['revision'], 'Coverage revision mismatch')
    inv = json.loads((HERE/'inventory.json').read_text())
    validate_design(inv, cov)
    runs = json.loads((EVIDENCE/'runs.json').read_text())
    for runner_info in runs.values():
        require(sha(runner_info['artifact']) == runner_info['sha256'], 'Runner evidence changed')
    for case in cov['cases']:
        key = case['id'][3:].rsplit('-', 1)[0]
        run = case.get('execution', {})
        if case['layer'] != 'unit' and key in BLOCKED:
            require(not run and case['status']=='blocked' and case['reason']==BLOCKED[key], 'Unresolved ' + key)
        if case['layer'] != 'unit' and key in INCOMPLETE and run:
            require(key in ADDED or key in BATCHES.get(Path(run['artifact']).stem, []), 'Partial evidence for ' + key)
        if case['layer'] == 'manual' and run:
            require(key=='MIG-06' and run['revision']==snapshot['revision']==ARCH_REVISION and
                    run['result']==case['status']=='passed' and run['exit_code']==0 and
                    run['artifact']==str(HERE/'architecture.md') and sha(run['artifact'])==run['sha256']==ARCH_SHA and
                    run['command']=='AI 模拟人工静态审查 architecture_check 及修复后复核' and
                    runs['migrations']['verified'] and runs['migrations']['exit_code']==0 and
                    runs['migrations']['revision']==snapshot['revision'], 'Missing independent architecture review')
            continue
        if run:
            require(run.get('verified') and run['after'] == run['revision'] == snapshot['revision'],
                    'Unverified execution')
            label = Path(run['artifact']).stem
            require(all(run[k] == runs[label][k] for k in ('artifact', 'sha256', 'metadata_sha256',
                        'original_sha256', 'exit_code', 'executed_at', 'command', 'revision', 'after', 'verified')),
                    'Execution metadata changed')
            log = Path(run['artifact']).read_text()
            require(case['status'] == run['result'] == 'passed' and run['exit_code'] == 0,
                    'Unexpected execution status')
            if key in ('UI-29','UI-32'):
                require(case['layer']=='e2e' and run==check_extra(key,runs,snapshot['revision']), 'Wrong UI evidence')
            elif label == 'g6':
                require(key=='MAIL-15' and case['layer']=='integration' and run['locator']==G6_METHOD and
                        run['deadline_sha256']==runs['deadline']['sha256'],
                        'Unexpected G6 execution')
                check_g6(runs['g6'], runs['deadline'])
            elif label in ('flow', 'reviews'):
                require(case['layer'] != 'unit' and http_matches(key, label, log) and
                        run.get('script_sha256') == FLOW_SHA and
                        (label != 'reviews' or run.get('reviews_sha256') == REVIEWS_SHA) and
                        run['locator'] == f'fixtures/{label}.py PASS {key}',
                        'HTTP case evidence missing for ' + key)
                if key in ('P13-10', 'P14-09'):
                    check_batch('P13-02' if key=='P13-10' else 'P14-01','review_races',runs,snapshot['revision'])
                if key in ('P03-02', 'P03-03'):
                    require(runs['maven']['verified'] and runs['maven']['exit_code'] == 0 and
                            runs['maven']['revision'] == runs['maven']['after'] == snapshot['revision'],
                            'Missing concurrent Maven run')
            elif label == 'ui':
                require(case['layer'] == 'e2e' and ui_matches(key, log) and
                        run['locator'] == 'apps/web/tests/g1-real.spec.ts G1-UI-' + UI_TESTS[key][0],
                        'Browser case evidence missing for ' + key)
            elif label in BATCHES:
                require(case['layer']!='unit' and run['locator']==batch_locator(label,key), 'Wrong suite')
                check_batch(key,label,runs,snapshot['revision'])
            elif label == 'maven' and key in ADDED and case['layer'] != 'unit':
                check_added(key,run,log)
            elif label == 'maven':
                cls, method = run['locator'].split('#')
                suite = json.loads(Path(run['method_index']).read_text())[cls]
                check_method(suite, cls, method, log)
                require(run['method_index'] == str(EVIDENCE/'junit.json'), 'Unexpected index path')
                if case['layer'] == 'integration':
                    require(IT_METHODS.get(key) == (cls, method) and
                            suite['xml_sha256'] == run['xml_sha256'], 'Incorrect integration binding')
                else:
                    require(case['layer'] == 'unit' and method in UNITS and
                            key.replace('-', '_') in method and
                            case['assertions'] == [dict(id='A1', expected=UNITS[method])] and
                            case['target']['symbol'] == run['locator'] and
                            suite['file'] == case['target']['file'], 'Incorrect JUnit binding')
            elif label == 'scale':
                check_scale(case, run, log)
            else:
                raise ValueError('Unknown acceptance evidence: ' + label)
        if 'reviews_sha256' in run:
            require(sha(HERE/'fixtures/reviews.py') == run['reviews_sha256'],'Reviews script changed')
        if 'script_sha256' in run:
            require(sha(HERE/'fixtures/flow.py') == run['script_sha256'],'HTTP script changed')
        if 'method_index' in run:
            require(sha(run['method_index']) == run['method_index_sha256'], 'Method evidence changed')
    gates = {}
    for gate in ('structure', 'design', 'execution', 'passed'):
        run = subprocess.run([sys.executable, CHECKER, '--root', '.', '--inventory', HERE/'inventory.json',
                              '--coverage', HERE/'coverage.json', '--gate', gate],
                             stdout=subprocess.PIPE, text=True)
        report = json.loads(run.stdout)
        require(run.returncode in (0, 1), report.get('errors'))
        gates[gate] = dict(exit_code=run.returncode, gate_met=report['gate_met'])
        if gate == 'passed':
            (HERE/'coverage-summary.json').write_text(run.stdout)
    passed_by_layer = {layer: sum(c['status']=='passed' and c['layer']==layer for c in cov['cases'])
                       for layer in sorted({c['layer'] for c in cov['cases']})}
    save(EVIDENCE/'gates.json', dict(revision=report['revision'], cases_passed=passed_by_layer, checker_sha256=sha(CHECKER), gates=gates,
                                    counts=report['counts'], semantic_reviews_complete=report['semantic_reviews_complete']))
    print(gates, report['counts'])
    return gates['passed']['exit_code']


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('run', type=Path, nargs='?')
    parser.add_argument('--check', action='store_true', help='Check archived evidence without importing logs')
    for arg, default in [('maven','backend.log'),('auth','authfinal.log'),('ui','ui/browser.log'),('web','web3.log')]:
        parser.add_argument('--' + arg, default=default)
    parser.add_argument('--g6', type=Path)
    parser.add_argument('--g6-before', type=Path)
    args = parser.parse_args()
    if args.check:
        return verify()
    if not args.run:
        parser.error('Specify the execution directory or --check')
    inv, cov, config = [json.loads((HERE/name).read_text())
                        for name in ('inventory.json', 'coverage.json', 'test-input.yaml')]
    validate_design(inv, cov)
    files = inputs()
    revision = 'sha256:' + digest(json.dumps(files, sort_keys=True).encode())
    EVIDENCE.mkdir(exist_ok=True)
    maven = args.run / args.maven
    results = methods(maven, files)
    runs = {
        'maven': runner(maven, 'maven', MAVEN, ['BUILD SUCCESS']),
        'auth': runner(args.run/args.auth, 'auth', AUTH, ['BUILD SUCCESS', 'CrossServiceAuthIT']),
        'ui': runner(args.run/args.ui, 'ui', UI, [' passed (', 'G1-UI-01']),
        'web': runner(args.run/args.web, 'web', WEB, ['Repository checks passed', 'Tests ', ' passed', 'built in']),
    }
    # Historical negative controls, separate from acceptance evidence.
    mutation_command = ('mvn -B -ntp -o -pl services/reservation -am -Dtest=ReservationRulesTest '
                        '-Dsurefire.failIfNoSpecifiedTests=false test')
    if (args.run/'mutant.log').exists():
        if (args.run/'fourth.log').exists():
            runs['before-mutation'] = runner(args.run/'fourth.log', 'before-mutation', MAVEN,
                                            ['BUILD SUCCESS', 'ReservationRulesTest', 'Tests run: 25, Failures: 0'])
        runs['mutant'] = runner(args.run/'mutant.log', 'mutant', mutation_command,
                                ['BUILD FAILURE', 'Failures: 3', 'P15_02', 'P15_05', 'P15_overlap'])
        runs['restored'] = runner(args.run/'restored.log', 'restored', mutation_command,
                                  ['BUILD SUCCESS', 'Tests run: 25, Failures: 0, Errors: 0, Skipped: 0'])
        runs['mutant']['change'] = '隔离副本 StatisticsController.measure 的 active[2]==0 改为 active[2]>=0'
        if (args.run/'unaltered.java').exists():
            runs['restored']['original_source_sha256'] = sha(args.run/'unaltered.java')
    if args.g6 is None and (args.run/'g6final.log').is_file():
        args.g6 = args.run/'g6final.log'
    for key, path, marker in [('g6', args.g6, 'BUILD SUCCESS'), ('g6-before', args.g6_before, 'BUILD FAILURE')]:
        if path:
            runs[key] = runner(path, key, None, [marker, 'NotificationPostgresIT'])
            if 'command' not in runs[key]:
                runs[key]['note'] = '只归档日志，未记录原命令与进程退出码。' + marker
    if (args.run/'reviews.log').exists():
        runs['reviews']=runner(args.run/'reviews.log','reviews','python3 -B '+str(HERE/'fixtures/reviews.py'),
            ['Review HTTP scenarios complete','reviews.py '+sha(HERE/'fixtures/reviews.py'),'flow.py '+sha(HERE/'fixtures/flow.py')])
    if (args.run/'flow.log').exists():
        runs['flow']=runner(args.run/'flow.log','flow','python3 '+str(HERE/'fixtures/flow.py'),
            ['G1 local HTTP scenarios complete','flow.py '+sha(HERE/'fixtures/flow.py')])
    if (args.run/'scale.log').is_file():
        runs['scale'] = runner(args.run/'scale.log', 'scale', 'python3 -B ' + str(HERE/'fixtures/scale.py'),
                               [SCALE_DATES, SCALE_SEATS, 'PASS cross-midnight history'])
    for label, keys in BATCHES.items():
        path = args.run/(label+'.log')
        if path.exists():
            cmd = 'python3 -Bu "$D/reminder_window.py"' if label=='window' else 'python3 -Bu "$D/fixtures/'+label+'.py"'
            if label=='mail_full_retry': cmd='python3 -Bu "$D/retry_probe.py"'
            if label=='api_matrix_operations': cmd='python3 -Bu "$D/operations_probe.py"'
            runs[label] = runner(path,label,cmd,['PASS '+key for key in keys])
    for label, marker in [('retention','R12 PASS post-purge'), ('checkin-live','reload CHECKED_IN'),
                          ('notice_clock','PASS BUDGET-01'),('cutoff','PASS UI-29'),('identity','PASS UI-32'),('deadline','PASS MAIL-15'),('open','GAP P15-27'),('pending','PARTIAL P03-06'),('ops_full_probe','GAP OPS-02'),
                          ('plain','BUILD SUCCESS'),('g5-provider','BUILD SUCCESS'),('contracts-retry','')]:
        path = args.run/(label+'.log')
        if path.exists():
            runs[label] = runner(path,label,None,[marker])
    save(EVIDENCE/'inputs.json', dict(head=git('rev-parse','HEAD'), revision=revision, files=files))
    save(EVIDENCE/'runs.json', runs)
    save(HERE/'inventory.json', inv)
    cov.update(revision=revision, inventory_sha256=sha(HERE/'inventory.json'))
    cov['cases'] = [c for c in cov['cases'] if c['layer'] != 'unit']
    cov['mappings'] = [m for m in cov['mappings'] if not m['case_id'].endswith('-unit')]
    require(len(cov['cases']) == len(cov['mappings']) == len(inv['obligations']), 'Unexpected base cases')
    by_id = {c['id']: c for c in cov['cases']}

    def bind(case, cls, method):
        suite = results[cls]
        require(method in [t['name'] for t in suite['methods']], method)
        require('void ' + method + '(' in Path(suite['file']).read_text(), method)
        case['target'] = dict(file=suite['file'], symbol=cls + '#' + method, command=MAVEN)
        if not runs['maven']['verified'] or runs['maven']['exit_code'] != 0:
            case.update(status='not_run', reason='Maven 测试无同版本进程元数据，见 runs.json')
            return
        case.update(status='passed', reason='', execution=dict(runs['maven'], result='passed',
                    revision=revision, environment='本机隔离 PG17，Maven 3.9.11，JDK21，g4-scope-it',
                    method_index=str(EVIDENCE/'junit.json'), method_index_sha256=sha(EVIDENCE/'junit.json'),
                    locator=cls + '#' + method))

    for case in cov['cases']:
        case.pop('execution', None)
        case.pop('target', None)
        case.update(status='not_run', reason='尚无覆盖本例全部断言的同版本证据')
    for method, expected in UNITS.items():
        for label in re.findall(r'[A-Z]\d{2}_\d{2}', method):
            key = label.replace('_','-')
            cid = 'TC-' + key + '-unit'
            case = dict(id=cid, title=key + ' 规则校验', layer='unit', design_status='ready',
                        assertions=[dict(id='A1', expected=expected)])
            bind(case, INTENT if key == 'L01-02' else RULES, method)
            cov['cases'].append(case)
            cov['mappings'].append(dict(obligation_id='O-'+key, case_id=cid, assertion_ids=['A1']))
    require({m['obligation_id'] for m in cov['mappings'] if m['case_id'].endswith('-unit')} ==
            {o['id'] for o in inv['obligations'] if 'unit' in o['required_layers']}, 'Missing unit layer')
    for key, note in {
        'P03-02': 'ReservationConcurrencyIT.twoStudentsCannotOccupyTheSameSeatButAdjacentTimesAreAllowed 断言 CREATED 与 409，未验 HTTP 201',
        'P03-08': '相邻时段创建断言 CREATED，未比对两个 ID',
        'L08-05': 'G1 和 G4 在不同夹具验证并发重放，缺同一请求的 HTTP 头及预约、来源、意图联合核对',
        'L01-03': 'ReservationConcurrencyIT.failedLedgerHistoryRollsBackIntentAndReservationThenSameKeySucceeds 的失败点为来源历史写入，非插入来源前',
        'L03-02': 'G1 和 G4 分别注入末项故障，缺同一事务中全部表回滚的核对',
        'L03-03': '同一 101 条测试验证最终提交，未由独立连接观察处理中的可见性',
        'P07-08': 'ReservationCheckinIT 已断言五次 422、429 与冷却，缺 P07 实际响应层验证',
        'DUE-02': 'ReservationCheckinIT 验证 10:10 补扫的 G1 终态和生效时间，仍缺 G4 实际释放与未多计分钟的核对',
        'L05-03': 'JdbcReservationIT.receiptRequiredAndManualRetryKeepsEvent 验证重排后成功，缺 HTTP 200',
        'MAIL-06': 'NotificationPostgresIT 覆盖三次拒绝后恢复，不覆盖完整重试耗尽',
        'UI-04': '待核对规则接口失效期间确认按钮禁用、输入保留和零提交证据',
        'UI-17': '待核对空态与断网的独立提示、重试及修改条件后恢复证据',
        **INCOMPLETE,
        'UI-02': 'G1-UI-01 已设计再次提交并回读原记录，仍缺 G4 来源未复制的核对',
        'UI-05': '待核对 G1-UI-03 双宽度日期切换、目录与明细证据',
        'UI-06': '待核对 G1-UI-02 双宽度 P05 原始截止及关联预约',
        'UI-08': 'G1-UI-04 验证当日八位码与禁缓存，未观察隐藏或跨午夜',
        'UI-10': '双宽度 G1-UI-01 缺另一预约签到步骤',
    }.items():
        cid, = [cid for cid in by_id if cid.startswith('TC-' + key + '-')]
        by_id[cid]['reason'] = note
    by_id['TC-P03-03-integration']['reason'] = 'ReservationConcurrencyIT.oneUserCannotBookOverlappingTimesAcrossRooms 覆盖协调器并发，待联合 HTTP 和数据库证据'
    backend = runs['maven']
    if backend['verified'] and backend['exit_code'] == 0:
        log = Path(backend['artifact']).read_text()
        for key, (cls, method) in IT_METHODS.items():
            require(key not in INCOMPLETE, 'Partial integration evidence for ' + key)
            suite = results[cls]
            check_method(suite, cls, method, log)
            env = '本机隔离 PostgreSQL，G1 真实迁移与事务，受控数据库时钟'
            if cls == STATS:
                env += '，G4 目录和历史使用端口夹具'
            by_id['TC-' + key + '-integration'].update(status='passed', reason='', execution=dict(
                backend, result='passed', environment=env, locator=cls + '#' + method,
                method_index=str(EVIDENCE/'junit.json'), method_index_sha256=sha(EVIDENCE/'junit.json'),
                xml_sha256=suite['xml_sha256']))
    scale = runs.get('scale', {})
    if scale.get('verified') and scale['exit_code'] == 0:
        log = Path(scale['artifact']).read_text()
        for cid, marker in SCALE_CASES.items():
            case = by_id[cid]
            result = dict(scale, result='passed', environment='隔离本机服务，103 间房，20 名合成学生，Asia/Shanghai',
                          fixture_hashes=SCALE_INPUTS, locator='fixtures/scale.py ' + marker)
            check_scale(case, result, log)
            case.update(status='passed', reason='', execution=result)
    ui_log = (args.run/args.ui).read_text()
    for key, (number, *_) in UI_TESTS.items():
        if runs['ui']['verified'] and runs['ui']['exit_code'] == 0 and ui_matches(key, ui_log):
            by_id['TC-' + key + '-e2e'].update(status='passed', reason='', execution=dict(
                runs['ui'], result='passed', revision=revision,
                environment='本机 HTTPS（端口由运行配置指定），Chrome，390 与 1280 宽，合成账户与全天开放房间',
                locator='apps/web/tests/g1-real.spec.ts G1-UI-' + number))
    # The G6 suite only covers MAIL-15 with the companion probe. MAIL-08 needs real mail.
    for label, environment in (
        ('flow', 'PG17、三个本机真实服务、独立学生和管理员会话，双线程屏障并发'),
        ('reviews', 'PG17、三个本机真实服务、学生和管理员会话，三条由结算产生的违约'),
    ):
        batch = runs.get(label, {})
        if not batch.get('verified') or batch['exit_code'] != 0:
            continue
        log = Path(batch['artifact']).read_text()
        for key in HTTP_CASES[label]:
            if not http_matches(key, label, log):
                continue
            if key in ('P03-02', 'P03-03') and not (backend['verified'] and backend['exit_code'] == 0):
                continue
            case, = [c for c in by_id.values() if c['id'].startswith('TC-' + key + '-')]
            result = dict(batch, result='passed', environment=environment,
                          locator=f'fixtures/{label}.py PASS {key}', script_sha256=FLOW_SHA)
            if label == 'reviews':
                result['reviews_sha256'] = REVIEWS_SHA
            case.update(status='passed', reason='', execution=result)
    primary = {c['id'][3:].rsplit('-',1)[0]:c for c in by_id.values()}
    if backend['verified'] and backend['exit_code']==0:
        for key,refs in ADDED.items():
            suite = results[refs[0].split('#')[0]]
            env = '本机 PG17、真实协调器与受控鉴权 HTTP 夹具' if key!='P15-26' else '本机 PG17、G4 切片端口夹具'
            evidence = dict(backend,result='passed',environment=env,locator=' + '.join(refs),
                            method_index=str(EVIDENCE/'junit.json'),method_index_sha256=sha(EVIDENCE/'junit.json'),
                            xml_sha256=suite['xml_sha256'])
            check_added(key,evidence,Path(backend['artifact']).read_text())
            primary[key].update(status='passed',reason='',execution=evidence)
    for label, keys in BATCHES.items():
        if label not in runs: continue
        for key in keys:
            check_batch(key,label,runs,revision)
            env = '本机专用 Compose、PG17、合成账户、受控业务时钟及 Mailpit，具体干预见 cases.md'
            if label=='mutation': env='独立源码副本，JDK21，离线 Maven，隔离负对照'
            if label=='migrations': env='本机独立 PG17 空库及升级库，真实服务 JAR'
            primary[key].update(status='passed', reason='', execution=dict(runs[label],result='passed',
                                environment=env,locator=batch_locator(label,key)))
    for key in ('UI-29','UI-32'):
        primary[key].update(status='passed', reason='', execution=check_extra(key,runs,revision))
    if 'g6' in runs:
        check_g6(runs['g6'], runs['deadline'])
        primary['MAIL-15'].update(status='passed',reason='',execution=dict(runs['g6'],result='passed',
            environment='独立 PG17 空库、回环 SMTP、受控时钟、结果未知与鉴权夹具',locator=G6_METHOD,
            deadline_sha256=runs['deadline']['sha256']))
    for key,reason in BLOCKED.items():
        require('execution' not in primary[key], 'Partial control cannot pass')
        primary[key].update(status='blocked',reason=reason)
    if revision==ARCH_REVISION and 'migrations' in runs and sha(HERE/'architecture.md')==ARCH_SHA:
        primary['MIG-06'].update(status='passed',reason='',execution=dict(
            result='passed',environment='只读 AI 代码检查，用户授权替代人工读码，无人工签字',
            command='AI 模拟人工静态审查 architecture_check 及修复后复核',revision=revision,
            artifact=str(HERE/'architecture.md'),sha256=ARCH_SHA,exit_code=0,
            executed_at='2026-12-17T00:26:08+08:00'))
    save(HERE/'coverage.json', cov)
    config.update(candidate_revision=revision, source_files=inv['sources'], coverage_gate='passed')
    require(config['baseline_change']['core_sha256'] == BASELINE, 'Config digest mismatch')
    config['commands'].update(unit=MAVEN, integration=MAVEN, auth=AUTH, e2e=UI, web=WEB)
    config['commands'].update(mail_full_retry='python3 -Bu "$D/retry_probe.py"',
                              api_matrix_operations='python3 -Bu "$D/operations_probe.py"')
    save(HERE/'test-input.yaml', config)
    return verify()


if __name__ == '__main__':
    try:
        sys.exit(main())
    except (OSError, ValueError, KeyError, TypeError, ET.ParseError) as error:
        print(error, file=sys.stderr)
        sys.exit(2)
