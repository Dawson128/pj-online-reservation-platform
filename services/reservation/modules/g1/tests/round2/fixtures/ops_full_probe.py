"""Read G6 runtime UI and actual component probes on a new disposable stack.
A local image ID is not a signed deployment manifest or repository digest.
"""
from ops_full import guard
from lab import *

browser=r"""
const {chromium}=require("playwright");
const assert=require("node:assert/strict");
async function run(){
 const base=process.env.G1_E2E_ORIGIN;
 assert.equal(base,"https://127.0.0.1:"+process.env.VITE_PORT);
 const browser=await chromium.launch({executablePath:process.env.G1_CHROME,
     env:{HOME:process.env.HOME,PATH:process.env.PATH,TMPDIR:process.env.TMPDIR}});
 try{
   const p=await browser.newPage({ignoreHTTPSErrors:true,serviceWorkers:'block'});
   await p.route('**/*',r=>new URL(r.request().url()).origin===base?r.continue():r.abort());
   p.setDefaultTimeout(12000);
   await p.goto(base+'/login');
   await p.getByLabel('校内账号',{exact:true}).fill('g1ops');
   await p.getByLabel('密码',{exact:true}).fill(process.env.G5_BOOTSTRAP_PASSWORD);
   await p.getByRole('button',{name:'登录校园空间',exact:true}).click();
   await p.waitForURL(base+'/');
   const response=p.waitForResponse(r=>new URL(r.url()).pathname==='/api/m3/admin/runtime');
   await p.goto(base+'/admin/overview');
   const result=await response;
   assert.equal(result.status(),200);
   const body=await result.json();
   assert.deepEqual(body.data.components.map(c=>c.name).sort(),['approval','maintenance','reservation','web']);
   for(const c of body.data.components){
     const card=p.getByRole('article').filter({hasText:'· '+c.name});
     await card.waitFor();
     if(c.available){
       assert(c.commit&&c.tag&&c.imageDigest);
       for(const value of [c.tag,c.commit,c.imageDigest])assert((await card.innerText()).includes(value));
     }else{
       assert((await card.innerText()).includes('不可用'));
       assert(c.error&&c.commit===null&&c.tag===null&&c.imageDigest===null);
     }
     console.log('CHECK OPS-02 runtime',c.name,'available='+c.available,'commit='+c.commit,
                 'tag='+c.tag,'digest='+c.imageDigest,'trace='+body.traceId);
   }
 }finally{await browser.close();}
}
run().catch(err=>{console.error('Runtime UI failed',err.name); process.exitCode=1;});
"""


def probe(path):
    try:
        with request.urlopen(service(1)+path,timeout=3) as response:
            return response.status,json.loads(response.read()).get("status","unknown")
    except error.HTTPError as r:return r.code,"no access"
    except (TimeoutError,OSError):return 0,"unreachable"


def health(phase):
    for path in ["/actuator/health/liveness","/actuator/health/readiness","/actuator/health"]:
        code,state=probe(path)
        print("CHECK OPS-02",phase,"reservation",path,code,state,flush=True)


def run():
    guard()
    print("ops_full_probe.py",sha256(Path(__file__).read_bytes()).hexdigest(),flush=True)
    for svc in ("web","reservation","approval","maintenance"):
        container=subprocess.check_output(["docker","compose","ps","-q",svc],text=True).strip()
        image=subprocess.check_output(["docker","inspect","--format","{{.Image}}",container],text=True).strip()
        assert re.fullmatch("sha256:[a-f0-9]{64}",image)
        print("CHECK OPS-02 local image",svc,image,flush=True)
    for schema in ("m1","m2","m3"):
        print("CHECK OPS-02",schema,"migration",sql(f"select version from {schema}.flyway_schema_history "
              "where success and version is not null order by installed_rank desc limit 1"),flush=True)
    subprocess.run(["node","-e",browser],check=True,timeout=50)
    health("before")
    # Pausing only this scenario's own PostgreSQL container exercises the real network dependency.
    db_name=project+"-postgres-1"
    try:
        compose("pause","postgres")
        assert subprocess.check_output(["docker","inspect","--format","{{.State.Paused}}",db_name],text=True).strip()=="true"
        health("database-paused")
    finally:
        compose("unpause","postgres")
    ready(1)
    assert sql("select 1")=="1"
    health("after")
    print("GAP OPS-02 requires the actual deployment manifest and dependency-aware version probes",flush=True)


if __name__=="__main__":run()
