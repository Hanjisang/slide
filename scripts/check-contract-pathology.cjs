const assert=require('node:assert/strict')
const fs=require('node:fs')
const crypto=require('node:crypto')
const {execFileSync}=require('node:child_process')
const env=Object.fromEntries(fs.readFileSync(process.argv[2],'utf8').trim().split(/\r?\n/).map(l=>l.split('=')))
assert.equal(env.INSTITUTION_CODE,'CONTRACT46')
let token
async function api(path,body){
 const r=await fetch('http://127.0.0.1:28998/api'+path,{method:body?'POST':'GET',headers:{'Content-Type':'application/json',...(token?{Authorization:'Bearer '+token}:{})},body:body?JSON.stringify(body):undefined})
 assert.equal(r.status,200,path)
 if(path.endsWith('/download'))return Buffer.from(await r.arrayBuffer())
 return (await r.json()).data
}
async function run(){
 token=(await api('/auth/login',{username:'admin',password:env.BOOTSTRAP_ADMIN_PASSWORD})).token
 assert.equal((await api('/report-progress')).institution,'CONTRACT46')
 const id=Date.now()
 const db='slide-contract462-mysql-1'
 const sql=input=>execFileSync('docker',['exec','-i',db,'sh','-c','MYSQL_PWD="$MYSQL_PASSWORD" mysql -umedical -NB medical_report'],{input,encoding:'utf8'}).trim()
 assert.equal(sql('SELECT institution_code FROM deployment_identity WHERE id=1'),'CONTRACT46')
 for(const src of ['HIS','LIS']){
  const no=src+id
  sql("INSERT INTO patient(source_system,source_id,quality_status) VALUES('"+src+"','"+no+"','PASSED'); INSERT INTO pathology_case(patient_id,pathology_no,specimen_name,created_at) VALUES(LAST_INSERT_ID(),'"+no+"','Synthetic',NOW()-INTERVAL 1 DAY)")
 }
 const spec=await api('/report-specs',{specCode:'P'+id,specName:'病理归集 '+id,businessType:'PATHOLOGY',version:'test',fileFormat:'CSV',transportMode:'HTTP'})
 for(const [sortOrder,fieldCode] of ['pathology_no','specimen_name'].entries())
   await api('/report-specs/'+spec.id+'/fields',{fieldCode,fieldName:fieldCode,sortOrder,required:true})
 await api('/report-progress/scope/'+spec.id,{source:'HIS'})
 const plan=await api('/report-plans',{name:'病理导出 '+id,specId:spec.id,executionMode:'GENERATE_ONLY',frequencyType:'MANUAL',periodType:'PREVIOUS_DAY',enabled:true})
 const job=(await api('/report-plans/'+plan.id+'/run',{})).batchId
 for(let i=0;i<60;i++){
  const row=(await api('/report-progress?dataset=PATHOLOGY&source=HIS')).rows.find(r=>r.id===job)
  if(row?.state==='BLOCKED'||row?.state==='FAILED')throw Error(row.detail)
  if(row?.state==='GENERATED'){
   const csv=await api('/report-batches/'+row.batch_id+'/download')
   const lines=csv.toString().trim().split(/\r?\n/)
   assert.equal(lines[0],'pathology_no,specimen_name')
   assert.equal(lines.length,row.total_count+1)
   assert(lines.includes('HIS'+id+',Synthetic'))
   assert(!lines.some(l=>l.includes('LIS')))
   const groups=await api('/report-progress/summary?'+new URLSearchParams({dataset:'PATHOLOGY',from:row.period_start,until:row.period_end}))
   assert(groups.some(g=>g.source_code==='HIS' && g.quantity===row.total_count))
   assert(groups.some(g=>g.source_code==='LIS'))
   console.log(job,row.batch_id,groups,lines,crypto.createHash('sha256').update(csv).digest('hex'))
   return
  }
  await new Promise(resolve=>setTimeout(resolve,1000))
 }
 throw Error('queue timeout')
}
run().catch(e=>{console.error(e);process.exitCode=1})
