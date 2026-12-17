"""Freeze independent additions before generating cases; never writes historical round2."""
import copy, hashlib, json
from pathlib import Path
HERE=Path(__file__).resolve().parent
ROOT=HERE.parents[5]
OLD=HERE.with_name('round2')
def sha(p): return hashlib.sha256(p.read_bytes()).hexdigest()
def save(name,d): (HERE/name).write_text(json.dumps(d,ensure_ascii=False,indent=2)+'\n')
# Fixed specification inputs, not inferred from implementation or execution output.
SPECS = [
('H01','历史开放不同','昨日09:00–10:00，今日09:00–11:00；查询昨日','显示昨日版本和09:00–10:00，单座分母60，不能套今日120'),
('H02','多段开放','单座昨日开放09:00–10:00及14:00–16:00，查询全天','显示两段且分母180，不把中间关闭区间计入'),
('H03','全天关闭','单座日历全天关闭且无预约','保留该房日行；分母0、占用率null，页面显示不适用'),
('H04','半日维修','单座09:00–11:00开放，10:00–11:00真实维修限制','显示维修建立/解除和来源；分母60，限制外区间保持'),
('H05','整室占用','两座09:00–11:00开放，10:00–11:00 WHOLE','两座均扣60分钟；分母120，展示WHOLE来源和时段'),
('H06','重叠去重','单座09:00–12:00开放，REPAIR 10:00–11:00与ADMIN 10:30–11:30重叠','并集90分钟仅扣一次，分母90，各独立来源可追溯'),
('H07','解除仍追溯','建立并解除维修/个人来源后查询其曾生效时段','返回建立/解除时间和原因，不因当前released删除历史有效区间'),
('H08','跨日切分','开放23:00–次日01:00，单座有效个人占用覆盖两小时','按Asia/Shanghai每日各60分钟，不重复或遗漏午夜边界'),
('H09','越权','仅statistics:read R1用户查询R1、显式R2及R2详情；另用学生/无会话访问','R1可读；R2统计与basis查询403、预约详情404；无会话401；无权用户不可取得来源或他人私密描述'),
('H10','明细复算','两座09:00–10:00开放，其中一座有效占用60分钟','依据开放/限制/个人来源明细独立并集复算分子60分母120占用率50%，页面与API一致'),
('H11','取消与历史','一座09:00–10:00先占30分钟，09:30维修取消并封锁剩余30分钟','当前有效预约计数排除取消；历史个人有效30分钟不抹掉，分子30分母30占用率100%'),
('H12','截至查询','两座09:00–11:00开放；第一座09:00–11:00已签到，第二座10:00–11:00未来预约；查询09:30','分子30分母60，占用率50%；reservationCount=2、futureReservationCount=1；measuredUntil=asOf=09:30，所有作用切片measuredTo不超过查询时刻；未来个人来源尚无已发生切片，未来记录仍保留在数量和预约明细'),
('H13','P18输入与分页边界','对GET /api/m1/statistics/basis逐项测试必填缺失、非法UUID/日期、不存在日历日期、page=0/1000001、pageSize=0/101、重复及未知参数、未知房间及登记前日期；再测试page=1000000、pageSize=1/100和末页之外','无效格式/分页请求400 VALIDATION_ERROR；未知房间及登记前日期404 NOT_FOUND；合法边界200，分页items/total正确且汇总不因分页丢失；末页之外items=[]保留total'),
('C01','本人取消','开始前本人取消RESERVED，再查统计及历史','当前预约计数排除CANCELLED_USER；取消原因时间保留，无新增违约'),
('C02','未签到取消','截止后结算为CANCELLED_NO_SHOW，再查统计及历史','预约计数排除取消，未签到违约独立计一次；已发生有效来源区间仍保留'),
('C03','系统取消','维护将未结束预约系统取消，再查统计及历史','预约计数排除CANCELLED_SYSTEM；系统取消数保留；历史实际占用不按终态归零'),
('C04','混合状态','同日建立RESERVED、CHECKED_IN、COMPLETED及三类取消各一条','预约计数仅前三条共3；三类取消各自历史仍可查，无重复计数'),
('C05','已完成','已签到预约到end结算COMPLETED后再查统计','COMPLETED计入预约/已签到统计，保留首次签到和历史实际占用，不因释放来源丢失'),
('C06','冲正','对未签到违约由授权人员合法CORRECT后查询','有效违约数减少一次，取消状态不复活为有效预约，原违约和纠错历史保留'),
('C07','签到后取消','CHECKED_IN本人取消被拒，另以维护系统取消','普通取消拒绝且统计不变；维护取消后排除有效预约计数，首次签到事实和实际历史占用保留'),
('C08','当日未来','查询当天09:30，存在10:00–11:00未来RESERVED及已取消未来记录','未来有效记录计入数量与明细；未来取消不计有效数量；未来段不进入占用率'),
('C09','明细一致','同一日期房间范围查询统计和MANAGED列表所有页','分类计数与逐条状态可复算；列表保留取消记录并明确状态，不能因计数排除而删除历史'),
('W01','提前进入','08:44:59进入09:00预约签到页','展示尚未开窗，按钮不可提交；服务端拒绝提前签到且无副作用'),
('W02','提前预填','08:44:59预填正确当日码，保持页面等待到08:45','保留输入；开窗后可签到，无需重新输入触发校验'),
('W03','开窗刷新','08:44:59打开页面，服务端时钟推进到08:45','页面自动重新核验并允许合法提交，不要求人工刷新；提交200且首次时间正确'),
('W04','焦点恢复','开窗前切后台，08:45后重新激活页面','重新获取当前预约与服务端时间，窗口状态刷新且输入保留'),
('W05','时钟偏差与新授权','浏览器时钟分别快/慢5分钟，在开窗/截止边界及服务端合法最后5分钟读取新详情；旧授权状态下跳跃本地时钟','旧授权到期仍禁用；收到服务端新allowedActions后允许合法签到/开始前取消，本地偏差不能遮蔽新授权；服务器已截止时即使旧页可点也拒绝且无签到副作用；与UI29仅本地时钟跳跃的旧授权到期校验分开'),
('W06','请求乱序','延迟开窗前详情响应，使开窗后新响应先到','迟到旧响应不覆盖新窗口/状态；不重复提交或复活已取消状态'),
('W07','断网恢复','开窗刷新请求断网或503，再恢复并点击重试','明确错误和重试入口，保留输入，不把故障当有效资格或自动换键提交'),
('W08','撤权','页面已开时撤销本人签到权限，再恢复焦点并提交','新请求拒绝，无签到/来源/成功事件副作用，不使用旧授权缓存'),
('W09','取消竞态','页面开着时另一入口系统取消该预约，再刷新/提交','显示取消并禁提交，后端拒绝，不能恢复预约或重复释放来源'),
('W10','截止边界','独立预约分别在09:14:59.999、09:15:00、09:15:00.001提交；截止前已开页面保留','仅截止前成功；等于/之后拒绝；迟到请求即使旧页面可点也不成功'),
('R01','完成后重签','本人已签到后自然COMPLETED，用新key和当前version重复check-in','HTTP200；首次签到时间不变，保持COMPLETED；无新增释放/历史/事件/违约'),
('R02','取消后签到','三类CANCELLED记录本人以新key当前version签到','拒绝，不恢复取消记录，不产生成功签到/释放/历史/事件/违约副作用'),
('R03','完成后取消','COMPLETED本人新key当前version调用普通cancel','拒绝，终态/首次签到/来源历史不变'),
('R04','他人重签','他人对已签到及COMPLETED记录用新key当前version签到','不可见404或动作范围拒绝；不返回他人成功详情，无副作用'),
]

P07_ACTION = 'P07 本人曾成功签到，后台结算为 COMPLETED 后以新键和当前版本再次签到'
P07_EXPECTED = '200，保留首次签到时间、COMPLETED 和原版本，无重复释放、历史、成功事件或违约'

def main():
 inv=json.loads((OLD/'inventory.json').read_text())
 assert len(inv['obligations'])==489
 inv['baseline_id']='G1-R2-FINAL-v2-20261217-P07'
 obligation, = [o for o in inv['obligations'] if o['id']=='O-P07-22']
 obligation.update(locator='技术 v2 L274 G1-P07，需求 v2 L96，业务验收补充 §R',
                   behavior=P07_ACTION+' → '+P07_EXPECTED)
 inv['review']={'status':'pending','reviewer':'','artifact':'','sha256':''}
 for src in inv['sources']:
  src['historical_sha256']=src['sha256'];src['sha256']=sha(ROOT/src['path'])
  src['version']='working-tree-sha256:'+src['sha256']
 supplement=HERE/'业务验收补充.md'
 inv['sources'].append(dict(id='FINAL',path=str(supplement.relative_to(ROOT)),sha256=sha(supplement),title='业务验收补充 H/C/W/R',version='2026-12-17'))
 inv['sources'].append(dict(id='P18',path='contracts/local/g1.md',sha256=sha(ROOT/'contracts/local/g1.md'),title='G1-P18契约',version='working-tree-sha256:'+sha(ROOT/'contracts/local/g1.md')))
 additions=[]
 for key,title,action,expected in SPECS:
  req='FINAL-'+key[0];layers=['api','integration'] if key=='H13' else ['integration','e2e'] if key[0]=='H' else ['e2e'] if key[0]=='W' else ['api','integration']
  additions.append(dict(id='O-F-'+key,requirement_ids=[req],acceptance_ids=[],source_id='FINAL',locator=('contracts/local/g1.md G1-P18 L82；技术v2 §4.1；业务验收补充.md #H' if key=='H13' else '业务验收补充.md #'+key[0]+'；对照需求v2 §3.3–3.7/6.5–6.6、技术v2 §6.1/9.1'),behavior=title+'：'+action+' → '+expected,applicability='applicable',reason='',required_layers=layers))
 for group in 'HCWR':
  inv['requirements'].append(dict(id='FINAL-'+group,source_id='FINAL',locator='业务验收补充.md #'+group+'；需求v2 §3.3–3.7、6.5–6.6',acceptance_ids=[]))
  ids=[x['id'] for x in additions if x['id'].startswith('O-F-'+group)]
  selected={'H':{'normal':ids,'branches':ids,'boundaries':['O-F-H03','O-F-H08','O-F-H12','O-F-H13'],'invalid':['O-F-H13'],'permissions':['O-F-H09'],'states':['O-F-H07','O-F-H11'],'time':['O-F-H01','O-F-H08','O-F-H12'],'persistence':['O-F-H07','O-F-H10','O-F-H11'],'interactions':[i for i in ids if i!='O-F-H13'],'nonfunctional':['O-F-H09']},'C':{'normal':ids,'branches':ids,'states':ids,'time':['O-F-C08'],'persistence':['O-F-C06','O-F-C09'],'permissions':['O-F-C07']},'W':{'normal':ids,'branches':ids,'boundaries':['O-F-W01','O-F-W03','O-F-W10'],'invalid':['O-F-W01','O-F-W10'],'permissions':['O-F-W08'],'states':['O-F-W09'],'idempotency':['O-F-W06','O-F-W07'],'concurrency':['O-F-W06','O-F-W09'],'recovery':['O-F-W07'],'time':['O-F-W01','O-F-W03','O-F-W05','O-F-W10'],'persistence':['O-F-W08','O-F-W09'],'interactions':ids},'R':{'normal':ids,'branches':ids,'permissions':['O-F-R04'],'states':ids,'idempotency':['O-F-R01'],'persistence':ids,'notifications':['O-F-R01','O-F-R02']}}[group]
  for dim in 'normal branches boundaries invalid permissions states idempotency concurrency recovery time persistence notifications interactions nonfunctional'.split():
   targets=selected.get(dim,[])
   inv['dimension_decisions'].append(dict(requirement_id='FINAL-'+group,dimension=dim,status='applicable' if targets else 'na',reason='确认验收补充该组增量的直接可观察行为' if targets else '此增量组未新增该维规则；完整旧489义务继续保留该维的原需求覆盖，本组不替代旧协议/权限/通知/工程检查。',obligation_ids=targets))
 inv['obligations']+=additions
 save('additions-inventory.json',dict(baseline_id=inv['baseline_id'],obligations=additions,origin='由原文与确认验收补充独立提取，先于coverage生成'))
 save('inventory.json',inv)
 # Only after inventory is persisted, generate the derived cases.
 cov=json.loads((OLD/'coverage.json').read_text());cov.update(baseline_id=inv['baseline_id'],inventory_sha256=sha(HERE/'inventory.json'),revision='UNEXECUTED',review=copy.deepcopy(inv['review']))
 for c in cov['cases']:
  c.pop('execution',None);c.update(status='not_run',reason='历史通过已失效；等待当前候选逐断言证据')
  if c['id']=='TC-P07-22-api':
   c.update(title=P07_ACTION,design_status='ready',assertions=[dict(id='A1',expected=P07_EXPECTED)],
            preconditions=['按 cases.md P07-22 建立独立 PG17 测试栈，创建本人及他人账号，首次签到后等后台结算。'],
            steps=[dict(id='S1',action='GET 已完成预约，取当前 version 和首次签到时间，以新键 POST /api/m1/reservations/{id}/check-in {expectedVersion,roomCode}。比较响应、前后详情及业务快照，核对首次请求不是重放。',assertion_ids=['A1']),
                   dict(id='S2',action='同键同体重放返回 200，另用他人账号签到应为 404，本人取消应为 409。每次检查业务快照不变。',assertion_ids=['A1'])],
            cleanup=['销毁本例独占测试栈和卷，保留脱敏 HTTP 日志及业务摘要。'])
 for spec,o in zip(SPECS,additions):
  key,title,action,expected=spec
  for layer in o['required_layers']:
   cid='TC-F-'+key+'-'+layer
   # Design is frozen independently; execution credit still requires current evidence.
   c=dict(id=cid,title=title,layer=layer,design_status='ready',status='not_run',reason='设计已补齐；等待当前候选全部断言的真实执行证据',assertions=[dict(id='A1',expected=expected)],preconditions=['隔离PG17、真实服务和受控Asia/Shanghai时钟；合成R1/R2及本人/他人/仅statistics:read授权用户；记录源码快照', 'e2e在390px和1280px分别运行' if layer=='e2e' else '真实事务/来源/历史/outbox读证据，不以端口mock替代真实G4'],steps=[dict(id='S1',action=action,assertion_ids=['A1'])],cleanup=['仅恢复本例合成数据快照和受控时钟，恢复网络故障；不修改用户账号/演示数据'])
   if key=='H13':
    checks=[('缺少roomId','400 VALIDATION_ERROR'),('缺少date','400 VALIDATION_ERROR'),('roomId非UUID','400 VALIDATION_ERROR'),('date格式非法','400 VALIDATION_ERROR'),('date=2026-02-30不存在的日历日期','400 VALIDATION_ERROR'),('page=0','400 VALIDATION_ERROR'),('pageSize=0','400 VALIDATION_ERROR'),('pageSize=101','400 VALIDATION_ERROR'),('重复roomId/date/page/pageSize标量参数逐项提交','每项400 VALIDATION_ERROR'),('附加未知参数','400 VALIDATION_ERROR'),('pageSize=1，依次查询第一和第二页','200；每页一条、切片不重复、total和汇总一致'),('pageSize=100合法上界','200；items不超过100，total与完整夹具数量一致，汇总不截断'),('page=1000000合法上界','200；小样本末页之外items=[]、total及summary保留'),('page=1000001超上界','400 VALIDATION_ERROR'),('有效UUID但房间不存在','404 NOT_FOUND'),('查询房间登记日期之前','404 NOT_FOUND'),('page超过最后一页但不超过协议上界','200；items=[]、total保留、summary与首页一致')]
    c['assertions']=[dict(id='A'+str(n),expected=action+' → '+outcome) for n,(action,outcome) in enumerate(checks,1)]
    c['steps']=[dict(id='S'+str(n),action='使用同一授权R1和固定快照，仅替换本项参数：'+action,assertion_ids=['A'+str(n)]) for n,(action,outcome) in enumerate(checks,1)]
   c['preconditions'] += ['使用本目录 cases.md 的 '+key[0]+' 夹具与接口步骤；先记录全部合成对象ID、当前version与时钟快照。']
   c['steps'] += [dict(id='S'+str(len(c['steps'])+1),action='按 cases.md '+key[0]+' 组具体接口/页面流程执行；核对本例所有预期，采集原始请求响应、状态/历史/来源/outbox前后快照；e2e必须两种宽度独立记录。',assertion_ids=['A1'])]
   cov['cases'].append(c);cov['mappings'].append(dict(obligation_id=o['id'],case_id=cid,assertion_ids=[x['id'] for x in c['assertions']]))
 save('coverage.json',cov)
 save('test-input.yaml',dict(mode='full-regression',scope='G1历史489义务+确认增量36；不声称全项目72REQ完整覆盖',base_revision='b02418cbc999dc6e38cd957e0bdd2a351ffee34d',candidate_revision='UNEXECUTED',source_files=inv['sources'],execution_preference='主Agent/T2/T3执行，T1独立设计',coverage_gate='passed',environment={'profile_path':'COMPOSE_FILE：实际隔离Compose文件列表由每批执行meta记录，不虚构固定路径','fixture_command':{'P07_22':'python3 -Bu services/reservation/modules/g1/tests/round2-final/fixtures/p07_completed.py','HC_R':'mvn -B -ntp -Pg4-scope-it verify','H_e2e':'python3 -Bu services/reservation/modules/g1/tests/round2-final/fixtures/basis_final.py','W_e2e':'python3 -Bu services/reservation/modules/g1/tests/round2-final/fixtures/window_final.py'},'clock_control':'Asia/Shanghai；Java ReservationFinalScenario.at；浏览器由window_bridge.py调隔离业务时钟，Playwright独立控制浏览器时钟','required_environment_keys':['COMPOSE_PROJECT_NAME','COMPOSE_FILE','G1_E2E_ORIGIN','G1_TEST_M1_PORT','G1_CHROME','G1_WINDOW_START'],'secret_reference':'G5_BOOTSTRAP_PASSWORD及数据库凭据只引用环境变量，不写值','mail_observation_seconds':None,'mail_observation_note':'H/C/W/R增量不新增邮件SLA；旧邮件义务仍按各自既有冻结观察窗口执行'}))
 (HERE/'编号映射.md').write_text('# 独立增量编号\n\n旧489义务与518用例全部保留；新增36义务62用例。\n\n'+'\n'.join(f"- O-F-{k} / TC-F-{k}-<layer>：{t}。{a}；预期：{e}" for k,t,a,e in SPECS)+'\n')
 print('Frozen',len(inv['obligations']),'obligations;',len(cov['cases']),'cases')
if __name__=='__main__':main()
