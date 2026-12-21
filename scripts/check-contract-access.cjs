const {execFileSync}=require('node:child_process')
const assert=require('node:assert/strict')
const fs=require('node:fs')
const crypto=require('node:crypto')
const env=Object.fromEntries(fs.readFileSync(process.argv[2],'utf8').trim().split(/\r?\n/).map(l=>l.split('=')))
assert.equal(env.INSTITUTION_CODE,'CONTRACT46')
const db='slide-contract462-mysql-1'
const docker=(args,input)=>execFileSync('docker',args,{input,encoding:'utf8'}).trim()
assert.equal(docker(['inspect','--format','{{index .Config.Labels "com.docker.compose.project"}}',db]),'slide-contract462')
const sql=input=>docker(['exec','-i',db,'sh','-c','MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot -NB medical_report --default-character-set=utf8mb4'],input)
assert.equal(sql('SELECT institution_code FROM deployment_identity WHERE id=1'),'CONTRACT46')
async function request(path,token,body,expected=200,method=body?'POST':'GET'){
 const res=await fetch('http://127.0.0.1:28998/api'+path,{method,headers:{'Content-Type':'application/json',...(token?{Authorization:'Bearer '+token}:{})},body:body?JSON.stringify(body):undefined})
 assert.equal(res.status,expected,path)
 if(expected===200)return (await res.json()).data
}
async function main(){
 const admin=(await request('/auth/login',null,{username:'admin',password:env.BOOTSTRAP_ADMIN_PASSWORD})).token
 const progress=await request('/report-progress',admin)
 assert.equal(progress.institution,'CONTRACT46')
 const user={username:'view'+Date.now(),password:crypto.randomUUID()}
 await request('/system/users',admin,{...user,role:'VIEWER'})
 const viewer=(await request('/auth/login',null,user)).token
 const source=sql("SELECT source_code FROM clean_rule WHERE argument='H10' ORDER BY id DESC LIMIT 1")
 assert.match(source,/^A[0-9]+$/)
 const body={source,kind:'LENGTH',field:'diagnosis_name',argument:'120',enabled:false}
 const counts=()=>sql('SELECT (SELECT COUNT(*) FROM clean_rule),(SELECT COUNT(*) FROM clean_revision),(SELECT COUNT(*) FROM report_scope)')
 const initial=counts()
 for(const [path,payload] of [['/cleaning/rules',body],['/report-progress/scope/1',{source}],['/cleaning/results/4/retry',{}],['/cleaning/legacy/1',{source}]]){
   await request(path,null,payload,401)
   await request(path,viewer,payload,403)
   await request(path,admin,payload,405,'PUT')
   console.log(path,'anonymous 401 viewer 403 PUT 405')
 }
 assert.equal(counts(),initial)
 const trigger='contract_guard_'+Date.now()
 sql("DELIMITER //\nCREATE TRIGGER "+trigger+" BEFORE INSERT ON operation_log FOR EACH ROW BEGIN IF NEW.operation='维护清洗与编码规则' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='contract-test'; END IF; END"+'//\nDELIMITER ;')
 try{
  await request('/cleaning/rules',admin,body,500)
  assert.equal(counts(),initial)
  console.log('audit insert failed, rule/revision/scope counts unchanged',initial)
 }finally{sql('DROP TRIGGER '+trigger)}
 const {id}=await request('/cleaning/rules',admin,body)
 await request('/cleaning/rules',admin,{...body,id,revision:1,enabled:true})
 await request('/cleaning/rules',admin,{...body,id,revision:1},400)
 await request('/cleaning/rules',admin,{...body,id,revision:2})
 const h=await request('/cleaning/rules/'+id+'/history',admin)
 assert.deepEqual(h.map(x=>x.revision),[3,2,1])
 assert(h.every(x=>x.actor==='admin'))
 console.log('optimistic revision and actor',id,h.map(x=>x.revision))
 const legacy=sql("INSERT INTO diagnosis(source_system,source_id,diagnosis_code,diagnosis_name,diagnosis_time) VALUES('HIS',UUID(),'H10','Synthetic condition','2001-01-01'); SELECT LAST_INSERT_ID();")
 const path='/cleaning/legacy/'+legacy
 assert((await request('/cleaning/legacy',admin)).some(x=>String(x.id)===legacy))
 await request(path,admin,{source})
 await request(path,admin,{source},400)
 assert.equal(sql("SELECT CONCAT(d.diagnosis_code,'/',r.output_data->>'$.diagnosis_code') FROM diagnosis d JOIN clean_result r ON r.business_id=d.id WHERE d.id="+legacy),'H10/J00')
 console.log('legacy original/projection H10/J00, repeat refused')
}
main().catch(e=>{console.error(e);process.exitCode=1})
