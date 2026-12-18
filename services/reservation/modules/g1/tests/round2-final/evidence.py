#!/usr/bin/env python3
"""Current evidence binding. No business test execution, no historical status reuse."""
import argparse, copy, hashlib, json, re, subprocess, sys, xml.etree.ElementTree as ET
from pathlib import Path
HERE=Path(__file__).resolve().parent;ROOT=HERE.parents[5]
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def load(p):return json.loads(Path(p).read_text())
def save(p,d):Path(p).write_text(json.dumps(d,ensure_ascii=False,indent=2)+'\n')
def require(v,msg):
 if not v:raise ValueError(msg)
def snapshot(base,files):
 base=Path(base).resolve(); names=sorted(set(files)); records={}
 for name in names:
  p=(base/name).resolve();require(p.is_relative_to(base),'path escapes candidate: '+name)
  require(p.is_file(),'snapshot missing file: '+name);records[name]=sha(p)
 digest=hashlib.sha256(json.dumps(records,sort_keys=True,separators=(',',':'),ensure_ascii=False).encode()).hexdigest()
 return dict(revision='sha256:'+digest,files=records)
def safe_artifact(text):
 # Reject credential-bearing raw logs rather than rewriting evidence silently.
 require(not re.search(r'(?im)(?:authorization\s*:\s*bearer\s+|(?:set-cookie|cookie)\s*:\s*[^\n]*?(?:session|token)=)[A-Za-z0-9_./+=-]{12,}',text),'credential-bearing artifact; provide separately hashed sanitized capture')
 require(not re.search(r'-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----',text),'private key in artifact')
def assertion_links(case,proofs):
 require(proofs and case['assertions'],'empty proof or assertion list')
 links=[]
 for index,proof in enumerate(proofs):
  loc=proof.get('locator')
  require(isinstance(loc,str) and loc.strip(),'missing evidence location')
  if proof.get('junit'):
   j=proof['junit']
   require(j.get('classname') and j.get('name')==loc,'invalid testcase location')
   links.append(dict(proof=index,method=j['classname']+'#'+loc))
  else:
   markers=proof.get('markers')
   require(isinstance(markers,list) and markers and all(isinstance(m,str) and m.strip() for m in markers) and loc in markers,'missing precise log markers')
   links.append(dict(proof=index,markers=markers))
 return {a['id']:links for a in case['assertions']}

P07_SCRIPT = str((HERE/'fixtures/p07_completed.py').relative_to(ROOT))
P07_MARKERS = ['CHECK P07-22 fresh key HTTP 200 COMPLETED original checkedInAt and version unchanged',
               'CHECK P07-22 replay 200 other 404 completed cancel 409 no business changes', 'PASS P07-22']

def validate_p07(case, meta, text):
 from build import P07_EXPECTED
 require(case['assertions']==[dict(id='A1',expected=P07_EXPECTED)],'unexpected P07-22 oracle')
 manifest=load(HERE/'p07-input.json')
 require(snapshot(ROOT,[P07_SCRIPT])==manifest,'P07-22 runner changed')
 require(meta['extra_revision']==meta['extra_after']==manifest['revision'],'P07-22 input mismatch')
 require(meta['command']=='python3 -Bu '+P07_SCRIPT and meta['exit_code']==0,'wrong P07-22 command or result')
 lines=text.splitlines()
 require(lines and lines[0]=='p07_completed.py '+manifest['files'][P07_SCRIPT] and
         lines[-1]==P07_MARKERS[-1] and all(line in lines for line in P07_MARKERS),'missing P07-22 checks')
 requests=re.findall(r'^(POST|GET) reservations/([a-f0-9-]+)(/check-in|/cancel)? (\d+) (\w+) \S+$',text,re.M)
 detail=('GET','','200','OK')
 success=('POST','/check-in','200','OK')
 expected=[success,detail,success,detail,success,('POST','/check-in','404','NOT_FOUND'),
           ('POST','/cancel','409','STATE_CONFLICT'),detail]
 require(len({r[1] for r in requests})==1 and [(r[0],*r[2:]) for r in requests]==expected,
         'unexpected P07-22 HTTP sequence or reservation')
 digests=re.findall(r'^CHECK unchanged ([a-f0-9]{32})$',text,re.M)
 require(len(digests)==4 and len(set(digests))==1,'incomplete P07-22 side effect checks')

def bind_verified(cov,bindings):
 # Only the rule-specific checks in auto_bind may supply records. A generic
 # file of green labels or user-provided JSON is never an execution oracle.
 by={c['id']:c for c in cov['cases']}
 evidence=HERE/'evidence';evidence.mkdir(exist_ok=True)
 require(len({item['case_id'] for item in bindings})==len(bindings),'duplicate evidence')
 for item in bindings:
  c=by[item['case_id']]
  require(item.get('bundle') and item.get('reviewed_by') and item.get('environment'),'missing reviewed bundle')
  require(item.get('assertion_evidence')==assertion_links(c,item['proofs']),'incomplete assertion mapping')
  records=[];metas=[]
  for proof in item['proofs']:
   raw=Path(proof['artifact']);m=load(proof['meta']);content=raw.read_text();safe_artifact(content)
   if c['id']=='TC-P07-22-api':validate_p07(c,m,content)
   for name,hashval in proof.get('used_extra_inputs',{}).items():
    require(sha(ROOT/'.local/g1-final/src'/name)==hashval,'used extension input changed before binding')
   accepted=cov['revision']
   if proof.get('revision_scope'):
    scope=proof['revision_scope'];base=load(HERE/'candidate.json')['files']
    require(all(base.get(n)==v for n,v in scope['files'].items()),'projection not subset of frozen candidate')
    accepted='sha256:'+hashlib.sha256(json.dumps(scope['files'],sort_keys=True,separators=(',',':'),ensure_ascii=False).encode()).hexdigest()
    require(scope['revision']==accepted,'projection digest mismatch')
    if proof.get('observed_snapshot'):
     observed=load(HERE/'before-ui.json')
     require(observed['revision']==proof['observed_snapshot']==('sha256:'+hashlib.sha256(json.dumps(observed['files'],sort_keys=True,separators=(',',':'),ensure_ascii=False).encode()).hexdigest()),'invalid earlier capture')
     require(all(observed['files'].get(n)==v for n,v in scope['files'].items()),'different server inputs')
     accepted=observed['revision']
    proof['revision_scope']={'revision':scope['revision'],'path':'backend-projection.json'}
   require(m['revision']==m['after']==accepted and m['sha256']==sha(raw) and m['exit_code']==0,'invalid companion evidence')
   require(m.get('command') and m.get('executed_at'),'missing companion provenance')
   if proof.get('junit'):
    j=proof['junit'];found=[t for t in ET.fromstring(content).iter('testcase') if t.get('classname')==j['classname'] and t.get('name')==j['name']]
    require(len(found)==1 and all(found[0].find(k) is None for k in ('failure','error','skipped')),'companion JUnit not passed')
   else:require(all(marker in content for marker in proof['markers']),'companion markers absent')
   if proof.get('used_extra_inputs'):
    extra=proof['used_extra_inputs']
    proof['used_extra_inputs']={'sha256':hashlib.sha256(json.dumps(extra,sort_keys=True,separators=(',',':'),ensure_ascii=False).encode()).hexdigest(),'files':len(extra)}
   if raw.suffix=='.log':
    # Store exact UTF-8 lines as JSON to retain trailing whitespace and line
    # terminators without adding ignored *.log files or broken Markdown.
    dest=evidence/(sha(raw)+'-lines.json')
    save(dest,raw.read_bytes().decode('utf-8').splitlines(keepends=True))
    proof['encoding']='utf8-lines'
   else:
    dest=evidence/(sha(raw)+raw.suffix)
    if not dest.exists():dest.write_bytes(raw.read_bytes())
   records.append(dict(proof,artifact=str(dest.relative_to(ROOT)),sha256=sha(dest),metadata=m,meta=None));metas.append(m)
  require(c['design_status']=='ready','bundle does not auto-resolve design gap')
  archive=evidence/(c['id']+'-bundle.json');save(archive,dict(case_id=c['id'],revision=cov['revision'],proofs=records,assertions=c['assertions'],assertion_evidence=item['assertion_evidence']))
  c.update(status='passed',reason='',execution=dict(result='passed',artifact=str(archive.relative_to(ROOT)),sha256=sha(archive),executed_at=max(m['executed_at'] for m in metas),command='; '.join(dict.fromkeys(m['command'] for m in metas)),environment=item['environment'],revision=cov['revision'],exit_code=0,reviewed_by=item['reviewed_by'],locator='联证中所有逐方法/逐批证据共同满足原断言'))
 save(HERE/'coverage.json',cov)

def gates(checker):
 results={}
 for case in load(HERE/'coverage.json')['cases']:
  ex=case.get('execution',{})
  if ex.get('artifact','').endswith('-bundle.json'):
   archive=ROOT/ex['artifact']
   require(sha(archive)==ex['sha256'],'altered case evidence')
   bundle=load(archive)
   require(bundle['case_id']==case['id'] and bundle['assertions']==case['assertions'],'wrong case or assertion')
   require(bundle['assertion_evidence']==assertion_links(case,bundle['proofs']),'invalid archived assertion links')
   require(bundle['revision']==ex['revision'],'bundle revision changed')
   for proof in bundle['proofs']:
    raw=ROOT/proof['artifact']
    require(sha(raw)==proof['sha256'],'archived companion changed')
    content=''.join(load(raw)).encode('utf-8') if proof.get('encoding')=='utf8-lines' else raw.read_bytes()
    require(hashlib.sha256(content).hexdigest()==proof['metadata']['sha256'],'raw evidence changed')
    if case['id']=='TC-P07-22-api':validate_p07(case,proof['metadata'],content.decode('utf-8'))
    if proof.get('markers'):
     require(all(m in content.decode('utf-8') for m in proof['markers']),'archived marker absent')
 for gate in ('structure','design','execution','passed'):
  cmd=[sys.executable,str(checker),'--root',str(ROOT),'--inventory',str((HERE/'inventory.json').relative_to(ROOT)),'--coverage',str((HERE/'coverage.json').relative_to(ROOT)),'--gate',gate]
  proc=subprocess.run(cmd,text=True,capture_output=True);report=json.loads(proc.stdout)
  save(HERE/('coverage-'+gate+'.json'),report);results[gate]=dict(exit_code=proc.returncode,gate_met=report.get('gate_met'),errors=report.get('errors',[]))
 save(HERE/'gates.json',results)
 cov=load(HERE/'coverage.json');save(HERE/'blockers.json',dict(cases=[{'id':c['id'],'status':c['status'],'design_status':c['design_status'],'reason':c.get('reason','')} for c in cov['cases'] if c['status']!='passed']))
 print(json.dumps(results,ensure_ascii=False));return max(x['exit_code'] for x in results.values())
def main():
 p=argparse.ArgumentParser();sub=p.add_subparsers(dest='op',required=True)
 s=sub.add_parser('snapshot');s.add_argument('--candidate',required=True);s.add_argument('--files',required=True,help='JSON list or newline separated relative file paths');s.add_argument('--output',required=True)
 f=sub.add_parser('freeze');f.add_argument('manifest')
 g=sub.add_parser('gates');g.add_argument('--checker',default=str(ROOT.parent/'test-coverage-workflow/scripts/check_coverage.py'))
 args=p.parse_args()
 if args.op=='snapshot':
  raw=Path(args.files).read_text();names=json.loads(raw) if raw.lstrip().startswith('[') else raw.splitlines();d=snapshot(args.candidate,names);save(args.output,d);print(d['revision'])
 elif args.op=='freeze':
  manifest=load(args.manifest);cov=load(HERE/'coverage.json')
  require(manifest.get('files') and manifest.get('revision'),'empty snapshot')
  computed='sha256:'+hashlib.sha256(json.dumps(manifest['files'],sort_keys=True,separators=(',',':'),ensure_ascii=False).encode()).hexdigest()
  require(manifest['revision']==computed,'snapshot digest mismatch')
  cov['revision']=manifest['revision']
  for c in cov['cases']:
   c.pop('execution',None);c['status']='blocked' if c['design_status']=='blocked' else 'not_run';c['reason']='当前快照未绑定证据' if c['design_status']!='blocked' else c['reason']
  save(HERE/'candidate.json',manifest);save(HERE/'coverage.json',cov)
  config=load(HERE/'test-input.yaml');config['candidate_revision']=manifest['revision'];save(HERE/'test-input.yaml',config)
 else:return gates(args.checker)
 return 0
if __name__=='__main__':
 try:sys.exit(main())
 except (ValueError,KeyError,OSError) as e:print(e,file=sys.stderr);sys.exit(2)
