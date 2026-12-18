"""G1 retention and recovery rehearsal. One fresh, explicitly disposable g1verifyN stack per run.
The clock and course register are synthetic. No production backup schedule or deletion receipt is inferred.
"""
from clock_lab import *

ops=Path("services/reservation/modules/g1/ops")
pg=["docker","compose","exec","-T","postgres"]
archive_sql=(ops/"retention.sql").read_bytes()


def guard():
    assert os.environ.get("G1_OPS_DISPOSABLE")==project
    expected=subprocess.check_output(["docker","compose","ps","-q","postgres"],text=True).strip()
    assert expected and subprocess.check_output(["docker","inspect","--format","{{.Name}}",expected],
            text=True).strip()=="/"+project+"-postgres-1"
    assert sql("select count(*) from m1.room where code in ('TEST-1','TEST-2')")=="2"
    assert sql("select count(*) from m2.account where user_code in ('g1student','g1ops')")=="2"


def dbexec(db,query):
    assert re.fullmatch("pj_g1_ops_[a-f0-9]{32}",db)
    return subprocess.check_output(pg+["psql","-XqAt","-v","ON_ERROR_STOP=1","-U","postgres","-d",db],
            input=query,text=True,timeout=30).strip()


def retention(db,oid,batch,end,receipt,mode,deny=None):
    # The SQL is never granted a production target. All mutation tests are against this new restore clone only.
    assert re.fullmatch("pj_g1_ops_[a-f0-9]{32}",db) and oid.isdigit()
    purge=mode=="purge"
    config=dict(target_db=db,target_oid=oid,batch_id=batch,course_end=end.isoformat(),
                receipt_sha256=receipt,mode=mode,catalog="RECOVERY_REVOKED" if purge else "RESTORABLE",
                confirmation=f"PURGE-G1/{db}/{batch}" if purge else "CHECK")
    args=pg+["psql","-XqAt","-U","migrate_m1","-d",db]
    for k,v in config.items(): args.extend(["-v",k+"="+v])
    result=subprocess.run(args,input=archive_sql,capture_output=True,timeout=65)
    if deny:
        assert result.returncode!=0 and deny.encode() in result.stderr
        return
    assert result.returncode==0,"G1 retention SQL failed"
    fields=result.stdout.decode().strip().split("|")
    assert fields[:2]==["G1_PURGED" if purge else "G1_RESTORE_PRECHECK_ONLY",batch]
    if purge: assert len(fields)==5 and fields[3]==receipt and int(fields[4])>0
    return fields


def verify_history(user,original,operations,point):
    result=call("reservations/"+original["id"],user)
    assert result==original and result["status"]=="CANCELLED_USER"
    for oid,created,event in operations:
        record=call("operations/"+oid,user)
        assert record["id"]==record["operationId"]==oid and record["ownerGroup"]=="G1"
        assert record["source"]=={"type":"PERSONAL","id":original["id"]}
        assert record["actorId"]==original["ownerId"] and record["roomId"]==original["roomId"]
        assert datetime.fromisoformat(record["createdAt"])==created
        assert record["eventId"]==event
    print("CHECK",point,"owner read cancelled reservation and both original operations",flush=True)


def history():
    clock()
    today=datetime.now(tz).replace(microsecond=0)
    end=(today-timedelta(days=89))
    before=end-timedelta(days=2)
    # Seed space metadata before the historical booking, only in this isolated demo.
    earliest=(before-timedelta(days=10)).isoformat()
    sql(f"""begin;
    update m1.room set created_at=least(created_at,'{earliest}') where code in ('TEST-1','TEST-2');
    update m1.opening_rule set created_at=least(created_at,'{earliest}');
    update m1.seat set created_at=least(created_at,'{earliest}');
    commit;""")
    at(before)
    user=login("student")
    start=(before+timedelta(days=1)).replace(hour=10,minute=0,second=0)
    original=cancel(user,post(user,start,"TEST-1-12"))
    rid=str(UUID(original["id"]))
    operations=[]
    for line in sql(f"""select id,to_char(created_at at time zone 'Asia/Shanghai','YYYY-MM-DD"T"HH24:MI:SS+08:00'),event_id from m1.g1_operation where source_id='{rid}'
            and source_type='PERSONAL' order by id""").splitlines():
        oid,created,event=line.split("|")
        operations.append((str(UUID(oid)),datetime.fromisoformat(created),str(UUID(event)) if event else None))
    assert len(operations)==2 and all(d<end for _,d,_ in operations)
    assert sql(f"""select count(distinct o.event_id) from m1.g1_operation p join m1.g1_outbox o
        on p.operation_id=o.operation_id where p.source_id='{rid}' and o.aggregate_id=p.source_id""")=="2"
    at(end-timedelta(hours=1))
    verify_history(user,original,operations,"before course end")
    passed("OPS-05")
    at(today)
    assert datetime.fromisoformat(sql("""select to_char(m1.clock_timestamp() at time zone 'Asia/Shanghai','YYYY-MM-DD"T"HH24:MI:SS+08:00')"""))==end+timedelta(days=89)
    verify_history(login("student"),original,operations,"89 days after course end")
    passed("OPS-06")
    return rid,end


# AES-GCM via built-in Node crypto. Input and key travel through anonymous pipes, never command-line arguments.
crypto="""
const c=require("node:crypto"), all=require("node:fs").readFileSync(0);
const key=all.subarray(0,32), body=all.subarray(32);
if(process.argv[1]==="seal"){
 const iv=c.randomBytes(12), enc=c.createCipheriv("aes-256-gcm",key,iv);
 process.stdout.write(Buffer.concat([iv,enc.update(body),enc.final(),enc.getAuthTag()]));
}else{
 const dec=c.createDecipheriv("aes-256-gcm",key,body.subarray(0,12));
 dec.setAuthTag(body.subarray(body.length-16));
 try{process.stdout.write(Buffer.concat([dec.update(body.subarray(12,-16)),dec.final()]));}
 catch(e){process.exitCode=9;}
}
key.fill(0);
"""


def crypt(action,key,body):
    return subprocess.run(["node","-e",crypto,action],input=key+body,capture_output=True,timeout=40)


def restore_rehearsal(rid,end):
    snapshot=f"""
    select r.status,r.version,r.room_id,r.seat_id,r.owner_id,c.state,c.released_at,
        (select count(*) from m1.claim_history where claim_id=c.id),
        (select count(*) from m1.reservation_history where reservation_id=r.id),
        (select count(*) from m1.g1_creation_intent where object_id=r.id),
        (select count(*) from m1.g1_operation where source_id=r.id),
        (select count(*) from m1.g1_outbox where aggregate_id=r.id)
    from m1.reservation r join m1.resource_claim c on c.source_type='PERSONAL' and c.source_id=r.id
    and c.room_id=r.room_id and c.seat_id=r.seat_id where r.id='{rid}'"""
    expected=sql(snapshot)
    assert expected.startswith("CANCELLED_USER|2|") and "|RELEASED|" in expected and expected.endswith("|2|2|1|2|2")
    # A logical-day rehearsal, separate from the seven-calendar-day operational requirement.
    window={}
    for day in range(8):
        key=bytearray(os.urandom(32))
        raw=subprocess.check_output(pg+["pg_dump","-U","postgres","--schema=m1","--format=custom","campus"],timeout=50)
        assert raw.startswith(b"PGDMP")
        sealed=crypt("seal",key,raw)
        assert sealed.returncode==0
        del raw
        window[day]=key,sealed.stdout
        if day>=7:
            expired_key,expired_bytes=window.pop(day-7)
            expired_key[:]=bytes(32)
            assert crypt("open",expired_key,expired_bytes).returncode==9
        assert list(window)==list(range(max(0,day-6),day+1))
        print("CHECK simulated backup day",day,"retained",list(window))
    key,archive=window[6]
    for i,(other,_) in window.items():
        if i!=6:other[:]=bytes(32)
    clone="pj_g1_ops_"+uuid4().hex
    subprocess.run(pg+["createdb","-U","postgres","-T","template0",clone],check=True,timeout=30)
    try:
        oid=dbexec(clone,"select oid from pg_database where datname=current_database()")
        batch=uid()
        digest=sha256(archive).hexdigest()
        retention(clone,oid,batch,end,digest,"restore-check")
        start=time.monotonic()
        plain=crypt("open",key,archive)
        assert plain.returncode==0
        subprocess.run(pg+["pg_restore","--exit-on-error","--single-transaction","-U","postgres","-d",clone],
                       input=plain.stdout,timeout=60,check=True)
        del plain
        assert dbexec(clone,snapshot)==expected
        print("PARTIAL OPS-03 encrypted m1 restore verified reservation, claim, histories, intent, operations, outbox",
              "restoreSeconds=%.3f"%(time.monotonic()-start),"archiveDigest="+digest,flush=True)
        print("GAP OPS-03 no eight-day backup history, scheduler, or seven-day expiry evidence",flush=True)
        # Destroy this test's in-memory working key. No claim about all host memory copies or external backup systems.
        key[:]=bytes(32)
        revoked=crypt("open",key,archive)
        assert revoked.returncode==9 and revoked.stdout==b""
        receipt=sha256(("fixture-key-invalid:"+digest).encode()).hexdigest()
        retention(clone,oid,batch,end,receipt,"purge","period still active")
        assert dbexec(clone,snapshot)==expected
        expired=end-timedelta(days=1)
        summary=retention(clone,oid,batch,expired,receipt,"purge")
        retention(clone,oid,batch,expired,digest,"restore-check","identity restore denied")
        tables=re.findall(r"(?im)^CREATE TABLE (\w+) ", "\n".join(
            p.read_text() for p in Path("db/m1/g1").glob("V*.sql")))
        assert len(tables)==14
        counts=dbexec(clone," union all ".join(f"select count(*) from m1.{table}" for table in tables))
        assert counts.splitlines()==["0"]*len(tables)
        assert dbexec(clone,f"select count(*) from m1.resource_claim where source_id='{rid}'")=="1"
        print("PARTIAL OPS-04 synthetic receipt, purge and expired restore gate verified","|".join(summary),flush=True)
        print("GAP OPS-04 no platform-wide erasure, anonymous rollup review or external revocation proof",flush=True)
    finally:
        subprocess.run(pg+["dropdb","-U","postgres",clone],check=True,timeout=30)


if __name__=="__main__":
    guard()
    print("ops_full.py",sha256(Path(__file__).read_bytes()).hexdigest(),flush=True)
    rid,end=history()
    restore_rehearsal(rid,end)
