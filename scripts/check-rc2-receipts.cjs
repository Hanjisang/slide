const assert=require('node:assert/strict')
const fs=require('node:fs')
const env=Object.fromEntries(fs.readFileSync(process.argv[2],'utf8').trim().split(/\r?\n/).map(line=>line.split('=')))
assert.equal(env.AT_SLIDE_CACHE_VOLUME,'slide-rc230_cache')
let token
async function api(path,body,status=200){
 const r=await fetch('http://127.0.0.1:29098/api'+path,{method:body?'POST':'GET',headers:{'Content-Type':'application/json',...(token?{Authorization:'Bearer '+token}:{})},body:body?JSON.stringify(body):undefined})
 assert.equal(r.status,status,path)
 return (await r.json()).data
}
async function run(){
 token=(await api('/auth/login',{username:'admin',password:env.BOOTSTRAP_ADMIN_PASSWORD})).token
 assert.equal((await api('/report-progress')).institution,'CONTRACT46')
 const fixture=await api('/configuration/pathology-cases',{pathologyNo:'SYN'+Date.now(),specimenName:'Synthetic',caseStatus:'CREATED'})
 const expected=new Map()
 const cases=[200,201,202,204,301,302,307,308,400,422,500].map(s=>[s,'valid',[200,201].includes(s)?'SUCCESS':[400,422].includes(s)?'FAILED':'UNKNOWN'])
 for(const variant of ['disconnect','other','short','empty','malformed','missing','reject'])cases.push([200,variant,variant==='reject'?'FAILED':'UNKNOWN'])
 for(const [status,variant,delivery] of cases){
   const {id}=await api('/report-batches',{reportType:'PATHOLOGY',format:'JSON',caseIds:[fixture.id],senderType:'HTTP',endpoint:'http://receiver:8765/receipt/'+status+'/'+variant})
   const path='/report-batches/'+id+'/send'
   const result=await api(path,{})
   assert.equal(result.delivery,delivery)
   if(delivery==='UNKNOWN')await api(path,{},400)
   expected.set(id,delivery==='UNKNOWN'?'DELIVERY_UNKNOWN':delivery)
   console.log(id,status,variant,result.delivery,result.message)
 }
 for(const [id,state] of expected){
   const batch=(await api('/report-batches')).find(b=>b.id===id)
   assert.equal(batch.status,state)
   assert.equal(batch.next_retry_time??null,null)
   assert.equal(batch.success_count,state==='SUCCESS'?1:0)
   const records=await api('/report-batches/'+id+'/records')
   assert.equal(records.length,1)
   assert.equal(records[0].status,state)
 }
 const ids=[...expected.keys()]
 assert.ok(ids.every(Number.isSafeInteger))
 const count=require('node:child_process').execFileSync('docker',['exec','-i','slide-rc230-mysql-1','sh','-c','MYSQL_PWD="$MYSQL_PASSWORD" mysql -NB -umedical medical_report'],{input:'SELECT COUNT(*) FROM report_batch WHERE next_retry_time IS NULL AND id IN ('+ids.join(',')+')',encoding:'utf8'})
 assert.equal(Number(count),expected.size)
 console.log('PASS',expected.size,'batch and record states, retry times and unknown replay refusals')
}
run().catch(e=>{console.error(e);process.exitCode=1})
