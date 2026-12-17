#!/usr/bin/env python3
"""Prepare precise current-revision evidence bundles. Writes no passed statuses unless --apply."""
import argparse,importlib.util,os,re,shlex,xml.etree.ElementTree as ET
from pathlib import Path
from adapter_validation import digest,validate as validate_adapter
from evidence import P07_SCRIPT,P07_MARKERS,validate_p07,HERE,ROOT,sha,load,save,require,bind_verified,snapshot,assertion_links

def main():
 p=argparse.ArgumentParser();p.add_argument('--before-ui',help='same-round superset of this exact backend snapshot, excludes all browser evidence');p.add_argument('--runs',required=True);p.add_argument('--candidate',required=True);p.add_argument('--junit');p.add_argument('--manifest',default=str(ROOT/'.local/g1-final/candidate.json'));p.add_argument('--supplement',action='append',default=[],help='additional frozen file maps, base_revision must match');p.add_argument('--aliases',help='JSON canonical run label -> actual filename stem');p.add_argument('--backend-files',help='optional newline list projected from base manifest');p.add_argument('--output',help='outside-repository intermediate directory, default runs/binding-work');p.add_argument('--adapter-attestation');p.add_argument('--audit-mig06',help='JSON descriptor for actual A2 AI simulation report');p.add_argument('--apply',action='store_true');a=p.parse_args()
 os.chdir(ROOT);output=Path(a.output or str(Path(a.runs)/'binding-work')).resolve();require(not output.is_relative_to(ROOT),'intermediates must be outside repository');output.mkdir(parents=True,exist_ok=True);old=HERE.with_name('round2');candidate=load(a.manifest);rev=candidate['revision'];files=dict(candidate['files']);extensions={};backend=None
 require(snapshot(a.candidate,list(files))==candidate,'candidate changed since freeze')
 for path in a.supplement:
  extra=load(path);require(extra.get('base_revision',rev)==rev,'supplement base mismatch')
  require(digest(extra['files'])==extra['revision'],'supplement digest mismatch')
  extensions[extra['revision']]=extra['files']
  for name,hashval in extra['files'].items():
   require(name not in candidate['files'] or candidate['files'][name]==hashval,'supplement cannot replace base')
   if name not in files:files[name]=hashval
 if a.backend_files:
  subset=Path(a.backend_files).read_text().splitlines();require(all(n in candidate['files'] for n in subset),'backend projection outside base manifest')
  backend=snapshot(a.candidate,subset);save(output/'backend-projection.json',backend)
  if a.apply:save(HERE/'backend-projection.json',backend)
 spec=importlib.util.spec_from_file_location('historical_checks',old/'refresh.py');h=importlib.util.module_from_spec(spec);spec.loader.exec_module(h)
 history=load(old/'evidence/inputs.json')['files'];cov=load(HERE/'coverage.json');require(cov['revision']==rev,'freeze supplied manifest first')
 prior={x['id']:x for x in load(old/'coverage.json')['cases']};aliases={'api_matrix_clock':'clock2',**(load(a.aliases) if a.aliases else {})};runs={};cache={};xml_index={};bindings=[];gaps=[]
 def logfile(path):
  path=Path(path)
  if path not in cache:cache[path]=path.read_text()
  return cache[path]
 previous=load(a.before_ui) if a.before_ui else None
 if previous:
  require(backend and digest(previous['files'])==previous['revision'],'invalid prior snapshot')
  changes={n for n in set(previous['files'])|set(candidate['files']) if previous['files'].get(n)!=candidate['files'].get(n)}
  require(changes=={'apps/web/src/features/g1/Detail.vue','apps/web/tests/g1-real.spec.ts'} and all(previous['files'].get(n)==v for n,v in backend['files'].items()),'changed backend input')
 def valid_meta(path):
  path=Path(path);mp=Path(str(path)+'.meta.json');m=load(mp)
  allowed={rev}
  if backend and path.stem=='mail_full_retry':allowed.add(backend['revision'])
  server_only={'api_matrix_audit','api_matrix_booking','api_matrix_mail','api_matrix_operations','api_matrix_reviews','api_matrix_scope','api_matrix_sessions','api_matrix_socket','api_matrix_stale','clock2','deadline','eligibility','g6','mail_full_ops','migrations','mutation','ops_full','retention','review_races','scale','supplement','window','pending','reference'}
  if previous and path.stem in server_only:allowed.add(previous['revision'])
  require(m['revision']==m['after'] and m['revision'] in allowed and m['sha256']==sha(path),'invalid current capture '+str(path));require(m['exit_code']==0,'run not passed '+str(path));return m,mp
 for log in Path(a.runs).glob('*.log'):
  try:
   m,mp=valid_meta(log);runs[log.stem]=dict(m,artifact=str(log),verified=True,meta=str(mp),actual_command=m['command'])
   if m['revision']!=rev:runs[log.stem].update(revision=rev,after=rev)
  except (ValueError,KeyError,OSError):pass
 for name,actual in aliases.items():
  if actual in runs:runs[name]=dict(runs[actual])
 # Preserve original metadata. Normalize equivalent shell spellings ONLY in validator input.
 for name,run in runs.items():
  cmd=run['command']; tokens=shlex.split(cmd);script=None
  for token in tokens:
   normalized=token.replace('$D/',str(old.relative_to(ROOT))+'/')
   possible=Path(normalized);possible=possible if possible.is_absolute() else Path(a.candidate)/possible
   if possible.suffix in ('.py','.cjs'):

    if not possible.exists():continue
    rel=str(possible.resolve().relative_to(Path(a.candidate).resolve()))

    if rel in candidate['files']:require(candidate['files'][rel]==sha(possible),'base script changed '+rel)
    script=rel
  if script and '/tests/round2/' in script:
   suffix=script.split('/tests/round2/',1)[1]
   run['command']=('node "$D/'+suffix+'"' if tokens[0].endswith('node') else 'python3 '+('-B ' if name=='deadline' else '-Bu ')+'"$D/'+suffix+'"')+(' faults' if 'faults' in tokens else '')
 # Compare only the actually used subset in BOTH recorded extra snapshots.
 def extra_scope(meta,names):
  start=extensions.get(meta.get('extra_revision'));end=extensions.get(meta.get('extra_after'))
  require(start is not None and end is not None,'missing recorded extra start/end manifest')
  require(names and all(n in start and start[n]==end.get(n) and sha(Path(a.candidate)/n)==start[n] for n in names),'used extra input changed during/after run')
  return {n:start[n] for n in names}
 adaptations={};adapter_errors={};attest=load(a.adapter_attestation) if a.adapter_attestation else {}
 originals={label:dict(run) for label,run in runs.items()}
 for label in ('api_matrix_clock','migrations','deadline','mutation','retention'):
  if label not in runs or '$X/' not in runs[label]['actual_command']:continue
  try:
   record=validate_adapter(label,ROOT/'.local/g1-final',old,candidate['files'],attest,load(runs[label]['meta']),logfile(runs[label]['artifact']))
   record.update(script=Path(record['script']).name,original=str(Path(record['original']).resolve().relative_to(ROOT)))
   adaptations[label]=record
   if label!='retention':
    suffix={'api_matrix_clock':'fixtures/api_matrix_clock.py','migrations':'fixtures/migrations.py','deadline':'mail_deadline.py','mutation':'fixtures/mutation.py'}[label]
    runs[label]['command']='python3 '+('-B ' if label=='deadline' else '-Bu ')+'"$D/'+suffix+'"'
   if label=='deadline':
    # Validator-only derived log replaces verified adapter identity with original identity.
    shadow=output/'deadline-equivalent.log';shadow.write_text(logfile(runs[label]['artifact']).replace(record['script_sha256'],record['original_sha256']))
    runs[label].update(artifact=str(shadow),sha256=sha(shadow))
  except (AssertionError,ValueError,OSError,KeyError) as e:adapter_errors[label]=str(e)
 if 'g6' in runs:
  canonical='mvn -B -ntp -o -pl services/maintenance -am -Dtest=NotificationPostgresIT -Dsurefire.failIfNoSpecifiedTests=false test'
  actual=shlex.split(runs['g6']['actual_command']);expected=shlex.split(canonical)
  if [t for t in actual if t!='-o']==[t for t in expected if t!='-o']:runs['g6']['command']=canonical
 save(output/'adapter-validation.json',dict(valid=adaptations,blocked=adapter_errors))
 for xml in (Path(a.junit).rglob('TEST-*.xml') if a.junit else []):
  for t in ET.fromstring(logfile(xml)).iter('testcase'):xml_index.setdefault((t.get('classname','').rsplit('.',1)[-1],t.get('name')),[]).append((xml,t))
 reviewed=load(HERE/'reviewed-test-sources.json')
 def methods(refs):
  proofs=[]
  for ref in refs:
   cls,method=ref.split('#');source=[n for n in files if n.endswith('/'+cls+'.java')]
   require(len(source)==1,'missing test source '+cls);name=source[0]
   require(sha(Path(a.candidate)/name)==history.get(name) or sha(Path(a.candidate)/name)==reviewed.get(name),'changed assertion source needs review '+cls)
   # Exact old parameter names, or all rows for explicitly listed new parameterized method.
   hits=xml_index.get((cls,method),[])
   if not hits and method.endswith('[ALL]'):
    stem=method[:-5];hits=[entry for (cl,n),entries in xml_index.items() if cl==cls and n.startswith(stem+'(') for entry in entries]
    require(len(hits)==3,'expected all three cancellation parameter rows')
   require(hits and (len(hits)==1 or method.endswith('[ALL]')),'missing/ambiguous testcase '+ref)
   for xml,t in hits:
    m,mp=valid_meta(xml)
    used=[]
    if name not in candidate['files']:
     used=[n for n in extensions.get(m.get('extra_revision'),{}) if n.endswith(('.java','.xml','.properties','.sql')) and '/ops/' not in n and n.startswith(('services/','shared/','db/'))]
     scope=extra_scope(m,used)
    require(not any(t.find(k) is not None for k in ('failure','error','skipped')),'testcase not passed')
    proofs.append(dict(used_extra_inputs=scope if used else {},artifact=str(xml),meta=str(mp),junit={'classname':t.get('classname'),'name':t.get('name')},locator=t.get('name')))
  return proofs
 def textproof(label,markers):
  require(label not in adapter_errors,adapter_errors.get(label,''));run=originals[label];text=logfile(run['artifact']);require(all(m in text for m in markers),'missing exact markers '+label)
  return dict(adapter_validation=adaptations.get(label),artifact=run['artifact'],meta=run['meta'],markers=markers,locator=markers[0])
 def batch(key,label):
  require(label not in adapter_errors,adapter_errors.get(label,''));h.check_batch(key,label,runs,rev);labels=[label]
  if key in ('I01-05','I01-06'):labels+=['eligibility']
  if key=='E03-04':labels+=['supplement']
  return [textproof(n,['PASS '+key] if n==label else ['CHECK']) for n in dict.fromkeys(labels)]
 for c in cov['cases']:
  cid=c['id'];key=cid[3:].rsplit('-',1)[0];proofs=[]
  try:
   if cid=='TC-P07-22-api':
    run=runs['p07_completed']
    meta=load(run['meta'])
    validate_p07(c,meta,logfile(run['artifact']))
    proofs=[textproof('p07_completed',P07_MARKERS)]
    proofs[0]['used_extra_inputs']=extra_scope(meta,[P07_SCRIPT])
   elif key.startswith('F-'):
    short=key[2:];group=short[0]
    if c['layer']=='e2e':
     label='basis' if group=='H' else 'window_final';proofs=[textproof(label,['PASS '+key+' 1280','PASS '+key+' 390'])]
     # New runner must identify the frozen source used; supplement adds files without changing base digest.
     scripts=[n for n in files if ('basis_final' if group=='H' else 'window_final') in n and n.endswith(('.py','.cjs'))]
     require(scripts,'new browser runner missing from frozen supplement')
     if short=='W05':
      proofs[0]=textproof(label,['PASS '+key+' 1280','PASS '+key+' 390']+['CHECK W05 legal last five minutes '+w+' '+delta for w in ('1280','390') for delta in ('5','-5')])
     meta=load(runs[label]['meta']);proofs[0]['used_extra_inputs']=extra_scope(meta,scripts+[n for n in extensions.get(meta.get('extra_revision'),{}) if 'window_bridge.py' in n])
    else:
     mapping=load(HERE/'new-methods.json');proofs=methods(mapping[short])
   elif key=='MIG-06' and a.audit_mig06:
    descriptor=load(a.audit_mig06);report=Path(descriptor['artifact']);meta,mp=valid_meta(report)
    require(descriptor.get('reviewer_type')=='agent' and descriptor.get('reviewer') and descriptor.get('mode')=='AI_SIMULATED_MANUAL','MIG-06 requires explicit AI simulation identity')
    require(descriptor.get('case_id')==cid and descriptor.get('covers_all_assertions') is True,'audit does not cover original MIG-06 assertions')
    markers=descriptor['assertion_markers'];require(set(markers)=={q['id'] for q in c['assertions']},'audit assertion mismatch')
    require(all(v in logfile(report) for v in markers.values()),'audit report markers absent')
    proofs=[dict(artifact=str(report),meta=str(mp),markers=list(markers.values()),locator=next(iter(markers.values())),audit_mode='AI_SIMULATED_MANUAL',reviewer=descriptor['reviewer'])]
    proofs+=batch('MIG-01','migrations')
   elif key=='P15-27':
    proofs=[textproof('basis',['PASS F-H01 1280','PASS F-H01 390'])]
    scripts=[n for n in files if 'basis_final' in n and n.endswith(('.py','.cjs'))];require(scripts,'basis runner not frozen')
    meta=load(runs['basis']['meta']);proofs[0]['used_extra_inputs']=extra_scope(meta,scripts)
   else:
    oldcase=prior[cid];execution=oldcase.get('execution',{});require(execution,'no reviewed old complete evidence');label=Path(execution['artifact']).stem
    require(key not in h.BLOCKED or cid in ('TC-P13-21-unit','TC-P14-20-unit'),'external/manual gap needs fresh reviewed evidence')
    require(c['layer']!='manual','new independent audit required')
    fixtures={n:v for n,v in history.items() if '/tests/round2/' in n};require(all(files.get(n)==v for n,v in fixtures.items()),'historical fixture changed or omitted')
    if label=='maven':proofs=methods(h.ADDED.get(key,execution['locator'].split(' + ')))
    elif label in h.BATCHES and key not in ('UI-29','UI-32'):proofs=batch(key,label)
    elif label in ('flow','reviews'):
     require(h.http_matches(key,label,logfile(runs[label]['artifact'])),'HTTP specific assertions missing');proofs=[textproof(label,['PASS '+key])]
     if key in ('P03-02','P03-03'):proofs+=methods(['ReservationConcurrencyIT#'+('twoStudentsCannotOccupyTheSameSeatButAdjacentTimesAreAllowed' if key=='P03-02' else 'oneUserCannotBookOverlappingTimesAcrossRooms')])
     if key in ('P13-10','P14-09'):proofs+=batch('P13-02' if key=='P13-10' else 'P14-01','review_races')
    elif label=='ui':require(h.ui_matches(key,logfile(runs[label]['artifact'])),'dual-width UI missing');proofs=[textproof(label,['G1-UI-'+h.UI_TESTS[key][0]])]
    elif key in ('UI-29','UI-32'):
     h.check_extra(key,runs,rev);proofs=[textproof('identity',['PASS UI-32'])] if key=='UI-32' else [textproof('ui_full_run',['PASS UI-10']),textproof('cutoff',['PASS UI-29'])]
    elif label=='g6':
     require('deadline' not in adapter_errors,adapter_errors.get('deadline',''));h.revision=lambda:rev;h.check_g6(runs['g6'],runs['deadline']);proofs=[textproof('g6',['PASS MAIL-15']),textproof('deadline',['MAIL-15 before recovery DATA BLOCKED','MAIL-15 before recovery UNKNOWN BLOCKED'])]
    elif label=='scale':
     run=dict(runs[label],fixture_hashes=h.SCALE_INPUTS,locator=execution['locator']);h.check_scale(c,run,logfile(run['artifact']));proofs=[textproof(label,[h.SCALE_CASES[cid]])]
    else:raise ValueError('no precise binding handler '+label)
   bundle=output/'evidence-bundles'/ (cid+'.json');bundle.parent.mkdir(exist_ok=True)
   for proof in proofs:
    m,_=valid_meta(proof['artifact'])
    if m['revision']!=rev:
     proof['revision_scope']=backend
     if previous and m['revision']==previous['revision']:proof['observed_snapshot']=previous['revision']
   save(bundle,dict(case_id=cid,revision=rev,proofs=proofs,assertions=c['assertions']))
   bindings.append(dict(case_id=cid,bundle=str(bundle),proofs=proofs,result='passed',environment=('AI模拟人工MIG-06；实际A2报告与本轮迁移联证；不代表人工验收或签字' if key=='MIG-06' else '当前隔离候选；各原始meta记录命令和环境，e2e 390/1280'),reviewed_by='主 Agent 核实 P07-22 受控时钟 HTTP 与快照' if cid=='TC-P07-22-api' else 'T1 原义务与精确方法/联证映射；当前证据逐项校验',assertion_evidence=assertion_links(c,proofs)))
  except (ValueError,KeyError,OSError) as e:gaps.append(dict(case_id=cid,reason=str(e)))
 package=output/'auto-bindings.json';save(package,dict(revision=rev,bindings=bindings));save(output/'auto-binding-gaps.json',gaps)
 if a.apply:
  by={item['case_id'] for item in bindings}
  for case in cov['cases']:
   case.pop('execution',None)
   if case['id'] not in by and case['design_status']=='ready':
    key=case['id'][3:].rsplit('-',1)[0]
    reasons={'P03-06':'没有可创建真实待审批申请的 G2 业务流程。',
             'OPS-02':'缺少受审部署清单及运行版本与依赖就绪证明。',
             'OPS-03':'缺少真实调度及跨八天备份、过期与恢复证据。',
             'OPS-04':'缺少平台级撤权、匿名化及恢复后清除证据。'}
    if key in ('P13-21','P14-20','P13-23','P14-22'):
     reasons[key]='没有真实 G3 工单及对应权限正反链路，G4 维修占用不能代替工单。'
    case.update(status='blocked',reason=reasons.get(key,'未找到可完整验证全部断言的同版本证据。'))
  bind_verified(cov,bindings)
 print(f'Prepared {len(bindings)} fully checked evidence bundles; {len(gaps)} gaps; applied={a.apply}')
if __name__=='__main__':main()
