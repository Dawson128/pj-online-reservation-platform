"""Run a real packaged reservation service against disposable PostgreSQL databases only."""
from pathlib import Path
from uuid import uuid4
import os,subprocess,time,tempfile,shutil,urllib.request,socket
assert __debug__ and os.environ["COMPOSE_PROJECT_NAME"]=="g1finish"
pg=["docker","exec","-i","g1finish-postgres-1"]
def dbcmd(*args,**kw):
    return subprocess.run(pg+list(args),check=True,**kw)
def sql(q,deny=False):
    proc=subprocess.run(pg+['psql','-XqAt','-v','ON_ERROR_STOP=1','-U','postgres','-d',db],text=True,input=q,capture_output=True)
    if deny:
        assert proc.returncode!=0 and "permission denied" in proc.stderr
    else:assert proc.returncode==0,proc.stderr
    return proc.stdout.strip()
def startup(location,fail=False):
    jar,=Path("services/reservation/target").glob("*-service-*.jar")
    with socket.socket() as server:
        server.bind(('127.0.0.1',0))
        port=server.getsockname()[1]
    env=dict(os.environ,DATABASE_USERNAME='app_m1',MIGRATION_USERNAME='migrate_m1',G1_JOBS_ENABLED='false',
        DATABASE_PASSWORD=os.environ['APP_M1_PASSWORD'],MIGRATION_PASSWORD=os.environ['MIGRATE_M1_PASSWORD'],
        DATABASE_URL=f'jdbc:postgresql://127.0.0.1:56472/{db}?currentSchema=m1',PORT=str(port),
        G5_AUTH_ALLOW_HTTP='true',SERVER_ADDRESS='127.0.0.1',SPRING_FLYWAY_LOCATIONS=location)
    with tempfile.TemporaryFile() as log:
        p=subprocess.Popen(['java','-Xmx256m','-jar',str(jar)],env=env,stdout=log,stderr=subprocess.STDOUT)
        ok=False
        try:
            for _ in range(160):
                if p.poll()!=None:break
                try:
                    if urllib.request.urlopen(f'http://127.0.0.1:{port}/actuator/health/liveness',timeout=.5).status==200:
                        ok=True;break
                except OSError:pass
                time.sleep(.25)
            log.seek(0)
            evidence=log.read().decode(errors="replace")
            if not ok and not fail:
                print([line[:180] for line in evidence.splitlines() if 'Caused by:' in line][:4])
            if fail:
                assert not ok and p.poll() not in [None,0] and 'division by zero' in evidence
            else:assert ok
            print('Flyway',db,'healthy',ok,'exit',p.poll(),flush=True)
        finally:
            if p.poll() is None:p.terminate()
            p.wait(20)
def hist():
    return sql("select version,checksum,success from m1.flyway_schema_history order by installed_rank")
def objects():
    return sql("select tablename from pg_tables where schemaname='m1' order by 1")
def seed():
    return sql("select r.id,s.id,r.code,s.code,r.version,s.version,r.created_at,s.created_at from m1.room r join m1.seat s on r.id=s.room_id order by 1,2")
def run(upgrade):
    sql('''create schema m1 authorization migrate_m1;
    grant usage on schema m1 to app_m1;
    alter default privileges for role migrate_m1 in schema m1 grant select,insert,update,delete on tables to app_m1;''')
    real='classpath:db/migration'
    versions=[f.name.split('__')[0][1:].replace('_','.') for f in sorted(Path("db/m1").glob('g*/*.sql'),key=lambda f:f.name)]
    if upgrade:
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp)/'scripts'
            shutil.copytree('db/m1/g4',root/'g4')
            startup('filesystem:'+str(root))
            original=hist()
            assert versions[3]=='20261206.050600.4.004' and len(original.splitlines())==4
            seed_sql=Path("infra/test/g1/demo.sql").read_text().split('set search_path=m1;')[1]
            sql('begin;set search_path=m1;'+seed_sql)
            master=seed()
            assert len(master.splitlines())==40
            shutil.copytree('db/m1/g1',root/'g1')
            final=sorted((root/'g1').glob('V*.sql'))[-1]
            with final.open('a') as f:f.write('\nSELECT 1/0;\n')
            startup('filesystem:'+str(root),True)
            assert len(hist().splitlines())==5 and seed()==master
            assert sql("select count(*) from information_schema.columns where table_schema='m1' and table_name='g1_operation' and column_name='recovered_at'")=='0'
            startup(real)
            assert hist().startswith(original) and seed()==master
            print('PASS MIG-04\nPASS MIG-02',flush=True)
    else:
        startup(real)
        assert {'reservation','reservation_history','room_code','violation','violation_correction','violation_appeal','resource_claim','g1_operation','g4_operation','g1_outbox','g4_outbox'}<=set(objects().splitlines())
        print('PASS MIG-01',flush=True)
        sql('begin;set local role app_m1;create table m1.probe(id int);rollback;',True)
        assert sql("select to_regclass('m1.probe') is null")=='t'
        print('PASS MIG-05',flush=True)
    assert [s.split('|')[0] for s in hist().splitlines()]==versions
    before=hist(),objects(),seed()
    startup(real)
    assert before==(hist(),objects(),seed())
    if upgrade:print('PASS MIG-03',flush=True)
for upgrade in (False,True):
    db='pj_g1_migration_'+uuid4().hex
    dbcmd('createdb','-U','postgres',db)
    try:run(upgrade)
    finally:dbcmd('dropdb','-U','postgres',db)
