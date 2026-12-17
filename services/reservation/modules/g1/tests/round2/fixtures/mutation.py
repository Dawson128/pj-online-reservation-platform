"""P07-31. Mutate one boundary in a temporary source copy, never in the working tree."""
from pathlib import Path
from tempfile import TemporaryDirectory
import hashlib,subprocess,shutil,xml.etree.ElementTree as ET

def digest(src):
    return hashlib.sha256(src.read_bytes()).hexdigest()

def run(root,src,stage,green):
    cmd='mvn -B -ntp -o -pl services/reservation -am test'
    print(stage,digest(src),cmd)
    reports=root/'services/reservation/target/surefire-reports'
    for prior in reports.glob('TEST-*.xml'):prior.unlink()
    p=subprocess.run(cmd.split(),cwd=root,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,text=True)
    print(stage,'exit',p.returncode)
    xml,=reports.glob('TEST-*.ReservationLifecycleTest.xml')
    tests=ET.parse(xml).getroot()
    print('xml',digest(xml),tests.attrib)
    for test in tests.findall('testcase'):
        if test.get('name','').startswith('window'):
            print(test.attrib, [n.get('message') for n in test])
    row,=[t for t in tests.findall('testcase') if t.get('name','').endswith('[4]') and t.get('name').startswith('window')]
    assert (p.returncode==0)==green and tests.get('errors')=='0' and tests.get('skipped')=='0'
    if green:assert tests.get('failures')=='0' and row.find('failure') is None
    else:
        failure=row.find('failure')
        assert failure is not None and 'CANCELLED_NO_SHOW' in failure.get('message') and 'CHECKED_IN' in failure.get('message')

assert __debug__
with TemporaryDirectory(prefix='g1mutant-') as d:
    root=Path(d)
    for name in subprocess.check_output(['git','ls-files','-co','--exclude-standard','-z']).decode().split('\0'):
        p=Path(name)
        if not name or not p.is_file() or p.is_symlink():continue
        (root/p).parent.mkdir(parents=True,exist_ok=True)
        shutil.copyfile(p,root/p)
    src,=(root/'services/reservation/modules/g1/src/main').rglob('domain/Reservation.java')
    checks,=(root/'services/reservation/modules/g1/src/test').rglob('ReservationLifecycleTest.java')
    assert 'TC-A-ACTION-08,09:15,CANCELLED_NO_SHOW' in checks.read_text()
    base=src.read_text()
    old=' || !now.isBefore(deadline())) {'
    assert base.count(old)==1
    run(root,src,'original',True)
    try:
        src.write_text(base.replace(old,' || now.isAfter(deadline())) {').replace("!checkedInAt.isBefore(start.plus(WINDOW))","checkedInAt.isAfter(start.plus(WINDOW))"))
        run(root,src,'mutant',False)
    finally:src.write_text(base)
    assert digest(src)==digest(src.relative_to(root))
    run(root,src,'restored',True)
    print('PASS P07-31')
