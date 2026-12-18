"""Exact, narrow adapters. No execution, no mutation of historical scripts or logs."""
import hashlib,json
from pathlib import Path

def digest(files):return 'sha256:'+hashlib.sha256(json.dumps(files,sort_keys=True,separators=(',',':'),ensure_ascii=False).encode()).hexdigest()
def validate(label,x,old,base,attestation,meta,log):
 paths={'api_matrix_clock':('clock2.py','fixtures/api_matrix_clock.py'), 'migrations':('migrations.py','fixtures/migrations.py'),'deadline':('deadline.py','mail_deadline.py'),'mutation':('mutation.py','fixtures/mutation.py'),'retention':('ops/test-retention.sh','../../ops/test-retention.sh')}
 local,origin=paths[label];adapt=x/local;original=(old/origin).resolve();raw=adapt.read_text();src=original.read_text()
 if label=='api_matrix_clock':
  expected='''# Run unaffected tests around the historical conflict, keeping the original fixture untouched.
import api_matrix_clock as tests
base=tests.terminal
def eligible(who,row,code,tags):
    assert tags==('P06-20','P07-22')
    base(who,row,code,(tags[0],None))
    print("BLOCKED P07-22 divergent historical oracle; evaluated separately in R01")
tests.terminal=eligible
tests.main()
'''
  assert raw==expected,'unreviewed clock adapter'
  assert 'BLOCKED P07-22 divergent historical oracle; evaluated separately in R01' in log
  assert not any(s.split()[:2]==['PASS','P07-22'] for s in log.splitlines())
 elif label=='migrations':assert raw==src.replace('g1finish','g1verify180').replace('56472','46032'),'migration changes outside container/port'
 elif label=='retention':assert raw==src.replace('g1finish','g1verify180').replace('cd "$(dirname "$0")"','cd services/reservation/modules/g1/ops'),'retention changes outside container/cd'
 else:
  start=src.index("subprocess.check_output(['git'");end=src.index('.split(',start)
  expected=src[:start]+'Path('+repr(str(x/'files'))+').read_text().strip().replace("\\n","\\0")'+src[end:]
  assert raw==expected,'adapter changes outside source enumeration'
  listed=(x/'files').read_text().strip().splitlines()
  assert len(listed)==len(set(listed)) and set(base).issubset(listed),'source list omits frozen inputs or duplicates'
 sha=lambda p:hashlib.sha256(p.read_bytes()).hexdigest()
 current=sha(adapt);prior=sha(original)
 # A pathname in command is not a run-time content fingerprint.
 captured=current in log or meta.get('adapter_sha256')==current
 if not captured:
  record=attestation.get(label,{})
  assert record.get('script_sha256')==current and record.get('log_sha256')==meta['sha256'] and record.get('executed_at')==meta['executed_at'] and record.get('reviewer') and record.get('statement')=='preserved adapter is the executed script','adapter runtime provenance needs explicit attestation: '+label
 record=dict(label=label,script=str(adapt),script_sha256=current,original=str(original),original_sha256=prior,transform='exact allowlisted text transform',runtime_hash_captured=captured,attestation=None if captured else attestation[label])
 return record
