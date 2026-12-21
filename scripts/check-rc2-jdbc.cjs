const assert=require('node:assert/strict')
const fs=require('node:fs')
const {execFileSync}=require('node:child_process')
const env=Object.fromEntries(fs.readFileSync(process.argv[2],'utf8').trim().split(/\r?\n/).map(l=>l.split('=')))
assert.equal(env.AT_SLIDE_CACHE_VOLUME,'slide-rc230_cache')
const db='slide-rc230-mysql-1'
const sql=input=>execFileSync('docker',['exec','-i',db,'sh','-c','MYSQL_PWD="$MYSQL_PASSWORD" mysql -NB -umedical medical_report --default-character-set=utf8mb4'],{input,encoding:'utf8'}).trim()
let token
async function api(path,body){
 const r=await fetch('http://127.0.0.1:29098/api'+path,{method:body?'POST':'GET',headers:{'Content-Type':'application/json',...(token?{Authorization:'Bearer '+token}:{})},body:body?JSON.stringify(body):undefined})
 assert.equal(r.status,200,path)
 return (await r.json()).data
}
async function main(){
 token=(await api('/auth/login',{username:'admin',password:env.BOOTSTRAP_ADMIN_PASSWORD})).token
 assert.equal((await api('/report-progress')).institution,'CONTRACT46')
 assert.equal(sql('SELECT institution_code FROM deployment_identity WHERE id=1'),'CONTRACT46')
 const source='J'+Date.now()
 const table='fixture_'+source
 sql("CREATE TABLE "+table+"(ts TIMESTAMP(6),dt DATETIME(6),dayval DATE); INSERT INTO "+table+" VALUES('2025-01-01 00:00:00.123456','2024-02-29 23:59:59.001','2024-02-29')")
 const ds=await api('/data-sources',{name:source,code:source,connectorType:'DATABASE',systemType:'HIS',databaseType:'MYSQL',
  username:'medical',password:env.MYSQL_PASSWORD,jdbcUrl:'jdbc:mysql://mysql:3306/medical_report?allowPublicKeyRetrieval=true&useSSL=false&serverTimezone=Asia/Shanghai'})
 await api('/data-sources/'+ds.id+'/test',{})
 let key=9007199254740993n
 const cases=[
  ['Timestamp','ts','2025-01-01 00:00:00.123456'],
  ['Date','dayval','2024-02-29 00:00:00.000000'],
  ['LocalDateTime','dt','2024-02-29 23:59:59.001000'],
  ['ISO',"'2024-02-29T23:59:59.987'",'2024-02-29 23:59:59.987000'],
  ['StringDate',"'2024-02-29'",'2024-02-29 00:00:00.000000'],
  ['Custom',"'29/02/2024 12:34:56.789'",'2024-02-29 12:34:56.789000','dd/MM/yyyy HH:mm:ss.SSS']
 ]
 let failures=0
 for(const [label,expr,expected,pattern] of cases){
  const id=String(key++)
  const name='病例 "Ω" & 合成'
  if(pattern)await api('/cleaning/rules',{source,kind:'DATETIME',field:'diagnosis_time',argument:pattern,enabled:true})
  async function collect(value){
   const executionContent="SELECT "+id+" source_id,'"+label+"' diagnosis_code,'"+name+"' diagnosis_name,NULL visit_id,'特殊 Ω' diagnosis_type,"+value+" diagnosis_time,NOW() updated_at FROM "+table+" WHERE NOW()>:lastSyncTime"
   const task=await api('/collect-tasks',{taskName:source+Math.random(),dataSourceId:ds.id,businessType:'DIAGNOSIS',enabled:false,executionContent,incrementalField:'updated_at',executionExpression:'1h'})
   const log=await api('/collect-tasks/'+task.id+'/execute',{})
   return (await api('/cleaning/results?source='+source)).find(r=>r.log_id===log.logId)
  }
  const first=await collect(expr)
  assert.equal(first.reason,'编码未匹配')
  const mapping={source,kind:'ICD-10',field:'diagnosis_code',argument:label,sourceName:name,targetCode:'J00',targetName:'Fixture',version:'TEST-ONLY',enabled:true}
  const rule=await api('/cleaning/rules',mapping)
  await api('/cleaning/rules',{...mapping,id:rule.id,revision:1,enabled:false})
  await api('/cleaning/rules',{...mapping,id:rule.id,revision:2})
  const retry='/cleaning/results/'+first.id+'/retry'
  const result=await api(retry,{})
  assert.equal(await api(retry,{}),result)
  const second=(await api('/cleaning/results?source='+source)).find(r=>r.previous_id===first.id)
  const saved=sql("SELECT source_system,source_id,DATE_FORMAT(diagnosis_time,'%Y-%m-%d %H:%i:%s.%f'),diagnosis_code,diagnosis_name,diagnosis_type,visit_id IS NULL FROM diagnosis WHERE source_system='"+source+"' AND source_id='"+id+"'")
  console.log(label,JSON.parse(first.raw_data).diagnosis_time,first.status,result,saved||'no row')
  try {
   assert.equal(result,'PASSED')
   assert.equal(saved,[source,id,expected,'J00','Fixture','特殊 Ω','1'].join('\t'))
   assert.equal(first.raw_data,second.raw_data)
   assert.equal(first.log_id,second.log_id)
   assert.equal(first.system_type,second.system_type)
   assert.equal(JSON.parse(second.raw_data).visit_id,null)
   assert.equal(JSON.parse(second.raw_data).diagnosis_name,name)
   assert.equal((await collect(expr)).status,'DUPLICATE')
   if(label==='Timestamp')assert.match((await collect('ts + INTERVAL 1 MICROSECOND')).reason,/冲突/)
   assert.equal(sql("SELECT COUNT(*) FROM diagnosis WHERE source_system='"+source+"' AND source_id='"+id+"'"),'1')
  } catch(e){failures++;console.error(label,e.message)}
 }
 assert.equal(failures,0)
 console.log('PASS: 6 missing mappings, typed replay, repeat retries, duplicate and microsecond conflict checks')
}
main().catch(e=>{console.error(e);process.exitCode=1})
