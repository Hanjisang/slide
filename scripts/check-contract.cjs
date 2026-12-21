const assert = require('node:assert/strict')
const fs = require('node:fs')
const crypto = require('node:crypto')
const env = Object.fromEntries(fs.readFileSync(process.argv[2],'utf8').trim().split(/\r?\n/).map(l=>l.split('=')))
assert.equal(env.INSTITUTION_CODE,'CONTRACT46')
const rc=env.AT_SLIDE_CACHE_VOLUME==='slide-rc230_cache'
const origin=rc?'http://127.0.0.1:29098/api':'http://127.0.0.1:28995/api'
const receiver=rc?'http://127.0.0.1:29097':'http://127.0.0.1:28997'
let auth
async function api(path, body, expected=200) {
  const response=await fetch(origin+path,{method:body?'POST':'GET',headers:{'Content-Type':'application/json',
    ...(auth?{Authorization:'Bearer '+auth.token}:{})},body:body?JSON.stringify(body):undefined})
  const data=await response.json()
  assert.equal(response.status,expected,path+' '+data.message)
  return data.data
}
const pause=ms=>new Promise(resolve=>setTimeout(resolve,ms))
async function waitFor(read) {
  for(let i=0;i<100;i++){const value=await read(); if(value)return value; await pause(1200)}
  throw Error('Queue timeout')
}
async function main(){
  auth=await api('/auth/login',{username:'admin',password:env.BOOTSTRAP_ADMIN_PASSWORD})
  assert.equal((await api('/report-progress')).institution,'CONTRACT46')
  assert((await fetch(receiver+'/confirm',{method:'POST'})).ok)
  const key=Date.now().toString().slice(-7)
  const sources=['A'+key,'B'+key]
  const rule=(source,kind,field,argument,extra={})=>api('/cleaning/rules',{source,kind,field,argument,enabled:true,...extra})
  const code=(source,argument)=>rule(source,'ICD-10','diagnosis_code',argument,
    {sourceName:'Synthetic condition',targetCode:'J00',targetName:'Fixture only',version:'TEST-ONLY'})
  for(const [index,source] of sources.entries()){
    const ds=await api('/data-sources',{name:source,code:source,connectorType:'DATABASE',systemType:index?'LIS':'HIS',
      databaseType:'MYSQL',username:'medical',password:env.MYSQL_PASSWORD,
      jdbcUrl:'jdbc:mysql://mysql:3306/medical_report?allowPublicKeyRetrieval=true&useSSL=false'})
    await api('/data-sources/'+ds.id+'/test',{})
    await rule(source,'FIELD','diagnosis_code','local_code')
    const trim=await rule(source,'TRIM','diagnosis_code','')
    if(rc){
      await rule(source,'TRIM','diagnosis_code','',{id:trim.id,revision:1,enabled:false})
      await rule(source,'TRIM','diagnosis_code','',{id:trim.id,revision:2,enabled:true})
    }
    await rule(source,'REQUIRED','diagnosis_name','')
    await rule(source,'DATETIME','diagnosis_time','yyyy/MM/dd HH:mm:ss')
    await rule(source,'KEY','source_id','')
    const local=index?'L20':'H10'
    await code(source,local)
    await api('/cleaning/rules',{source,kind:'ICD-10',field:'diagnosis_code',argument:local,enabled:true,
      sourceName:'Synthetic condition',targetCode:'J01',targetName:'Conflict',version:'TEST-ONLY'},400)
    const rows=[['one',local],['one',local],['two','UNKNOWN'],['three',local]]
    const sql=rows.map(([id,c],i)=>"SELECT '"+id+"' source_id,' "+c+" ' local_code,'Synthetic condition' diagnosis_name,"+
      (i===3?"'not-a-date'":"DATE_FORMAT(NOW() - INTERVAL 1 DAY,'%Y/%m/%d %H:%i:%s')")+" diagnosis_time,NOW() updated_at").join(' UNION ALL ')
    const task=await api('/collect-tasks',{taskName:source,dataSourceId:ds.id,businessType:'DIAGNOSIS',enabled:false,
      executionContent:'SELECT * FROM ('+sql+') x WHERE updated_at>:lastSyncTime',incrementalField:'updated_at',executionExpression:'1h'})
    const log=await api('/collect-tasks/'+task.id+'/execute',{})
    const trace=await api('/cleaning/results?source='+source)
    console.log(source,log,trace.map(row=>[row.id,row.status,row.reason]))
    assert.deepEqual(trace.map(r=>r.status).sort(),['DUPLICATE','PASSED','PENDING','PENDING'])
    const passed=trace.find(r=>r.status==='PASSED')
    assert.equal(JSON.parse(passed.raw_data).local_code,' '+local+' ')
    assert.equal(JSON.parse(passed.output_data).diagnosis_code,'J00')
    const missing=trace.find(r=>r.reason==='编码未匹配')
    assert(missing)
    await code(source,'UNKNOWN')
    const retry='/cleaning/results/'+missing.id+'/retry'
    assert.equal(await api(retry,{}),'PASSED')
    assert.equal(await api(retry,{}),'PASSED')
    assert.equal((await api('/cleaning/results?source='+source)).length,5)
  }
  const spec=await api('/report-specs',{specCode:'AT'+key,specName:'合成诊断 '+key,businessType:'DIAGNOSIS',version:'test',fileFormat:'CSV',transportMode:'HTTP'})
  for(const [sortOrder,fieldCode] of ['source_system','source_id','diagnosis_code','diagnosis_time'].entries())
    await api('/report-specs/'+spec.id+'/fields',{fieldCode,fieldName:fieldCode,required:true,sortOrder})
  const plan=async (name,auto)=>api('/report-plans',{name:name+key,specId:spec.id,executionMode:auto?'GENERATE_ONLY':'GENERATE_AND_SEND',
    frequencyType:auto?'CRON':'MANUAL',cronExpression:auto?'*/10 * * * * *':'',periodType:'PREVIOUS_DAY',enabled:true})
  const scheduled=await plan('定时导出',true)
  const check=async (id,state)=>waitFor(async()=>{
    const row=(await api('/report-progress?dataset=DIAGNOSIS')).rows.find(r=>r.id===id)
    if(row?.state==='BLOCKED')throw Error(JSON.stringify(row))
    return row?.state===state && row
  })
  const timed=await waitFor(async()=> (await api('/report-progress')).rows.find(r=>r.task_name==='定时导出'+key && r.state==='GENERATED'))
  const download=async row=>{
    const res=await fetch(origin+'/report-batches/'+row.batch_id+'/download',{headers:{Authorization:'Bearer '+auth.token}})
    assert.equal(res.status,200)
    const bytes=Buffer.from(await res.arrayBuffer())
    const lines=bytes.toString().trim().split(/\r?\n/)
    assert.equal(lines[0],'source_system,source_id,diagnosis_code,diagnosis_time')
    assert.equal(lines.length-1,row.total_count)
    assert(lines.slice(1).every(l=>l.includes(',J00,')))
    return {lines,hash:crypto.createHash('sha256').update(bytes).digest('hex')}
  }
  await api('/report-plans/'+scheduled.id,{name:'定时导出'+key,specId:spec.id,executionMode:'GENERATE_ONLY',
    frequencyType:'CRON',cronExpression:'*/10 * * * * *',periodType:'PREVIOUS_DAY',enabled:false})
  const file=await download(timed)
  for(const s of sources)assert.equal(file.lines.filter(l=>l.startsWith(s+',')).length,2)
  console.log('scheduled',scheduled.id,timed.id,file.hash,file.lines.filter(l=>sources.includes(l.split(',')[0])))
  await api('/report-progress/scope/'+spec.id,{source:sources[0]})
  for(const [mode,state] of [['confirm','SUCCESS'],['reject','FAILED'],['disconnect','DELIVERY_UNKNOWN'],['pending','DELIVERY_UNKNOWN']]){
    await fetch(receiver+'/'+mode,{method:'POST'})
    const task=await plan(mode,false)
    const {batchId:id}=await api('/report-plans/'+task.id+'/run',{})
    const row=await check(id,state)
    const csv=await download(row)
    assert.equal(row.total_count,2)
    assert(csv.lines.slice(1).every(l=>l.startsWith(sources[0]+',')))
    const path='/report-batches/'+row.batch_id
    const receipts=async()=> (await (await fetch(receiver+'/history')).json()).filter(a=>a.batch===String(row.batch_id))
    if(mode==='disconnect'||mode==='pending'){
      await api(path+'/send',{},400)
      assert.equal((await receipts()).length,mode==='pending'?1:0)
      await api(path+'/delivery-review',{outcome:mode==='pending'?'RECEIVED':'NOT_RECEIVED',reason:'Synthetic receiver inventory verified'})
    }
    if(mode==='disconnect'||mode==='reject'){
      await fetch(receiver+'/confirm',{method:'POST'})
      await api(path+'/send',{})
    }
    const done=await check(id,'SUCCESS')
    assert.equal(done.success_count,2)
    assert.deepEqual((await receipts()).map(r=>r.hash),[csv.hash])
    const history=await api('/report-progress/events?jobId='+id)
    assert(history.some(e=>e.result===state))
    console.log(mode,id,row.batch_id,csv.hash,history.map(e=>e.reason_code||e.result))
  }
  const totals=await api('/report-progress/summary?'+new URLSearchParams({dataset:'DIAGNOSIS',from:timed.period_start,until:timed.period_end}))
  console.log('summary',totals)
  for(const [i,s] of sources.entries())assert(totals.some(t=>t.source_code===s && t.quantity===2 && t.delivery===(i?'PENDING':'CONFIRMED')))
}
main().catch(e=>{console.error(e);process.exitCode=1})
