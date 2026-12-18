"""Add an immediate observation to the stock G6 integration test in an isolated copy."""
from pathlib import Path
from tempfile import TemporaryDirectory
from hashlib import sha256
import os
import re
import shutil
import subprocess

if not __debug__ or not re.fullmatch(r'jdbc:postgresql://127[.]0[.]0[.]1:[0-9]+/pj_g6_notify_it_[a-z0-9_]+',
                                    os.environ.get('G6_IT_DATABASE_URL','')):
    raise SystemExit('Disposable local PG database required')
with TemporaryDirectory(prefix='g1-mail-deadline-') as folder:
    root=Path(folder)
    for name in subprocess.check_output(['git','ls-files','-co','--exclude-standard','-z']).decode().split('\0'):
        p=Path(name)
        if not p.is_file() or p.is_symlink() or not name.startswith(('contracts/','tests/','services/','shared/','db/','pom.xml','.mvn/')):
            continue
        (root/p).parent.mkdir(parents=True,exist_ok=True)
        shutil.copyfile(p,root/p)
    src,=(root/'services/maintenance').rglob('NotificationPostgresIT.java')
    worker,=(root/'services/maintenance').rglob('NotificationWorker.java')
    assert worker.read_bytes()==worker.relative_to(root).read_bytes()
    base=src.read_text()
    anchor='                        for(String table:List.of("g6_notification","g6_operation"))\n                            db.update("update "+table+" set updated_at=updated_at-interval \'4 minutes\',"+'
    assert base.count(anchor)==1
    probe='''                        // Observe immediately, before advancing the fixture clock or resuming SMTP.
                        var rid=db.queryForObject("""
                                select o.id from g6_operation o join g6_notification n using(event_id)
                                where o.event_id=? and o.status='BLOCKED' and o.next_retry_at=n.next_retry_at
                                  and n.attempt_count=3 and n.batch_count=3
                                  and n.next_retry_at=n.updated_at+interval '15 minutes'
                                  and o.updated_at between n.updated_at and n.updated_at+interval '5 minutes'
                                """,String.class,delayed);
                        var list=request();
                        list.setParameter("status","BLOCKED");
                        list.setParameter("needsAttention","true");
                        var ctl=new NotificationController(db,tx,external);
                        int matches=0;
                        for(var entry:JSON.valueToTree(ctl.routes(list)).path("data").path("items")){
                            if(!entry.path("eventId").asString().equals(delayed.toString()))continue;
                            assertEquals(rid,entry.path("id").asString());
                            assertTrue(entry.path("needsAttention").asBoolean());
                            assertTrue(entry.path("error").path("message").asString().contains("需人工核查"));
                            matches++;
                        }
                        assertEquals(1,matches);
                        System.out.println("MAIL-15 before recovery "+(subject==worker?"DATA":"UNKNOWN")+
                                " BLOCKED visible, attempts=3 delay=900 event="+delayed);
'''
    src.write_text(base.replace(anchor,probe+anchor))
    print('test sha256',sha256(base.encode()).hexdigest(),'instrumented',sha256(src.read_bytes()).hexdigest())
    print('worker',sha256(worker.read_bytes()).hexdigest(),'probe',sha256(Path(__file__).read_bytes()).hexdigest())
    result=subprocess.run('mvn -B -ntp -o -pl services/maintenance -am -Dtest=NotificationPostgresIT -Dsurefire.failIfNoSpecifiedTests=false test'.split(),
                          cwd=root,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,text=True)
    for line in result.stdout.splitlines():
        if 'MAIL-15' in line or 'BUILD ' in line or '[ERROR]' in line or 'Tests run:' in line:
            print(line)
    assert result.returncode==0 and result.stdout.count('MAIL-15 before recovery ')==2 and 'PASS MAIL-15' in result.stdout
