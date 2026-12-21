// Run only against the isolated synthetic MySQL instance. Retain both databases.
const {execFileSync}=require('node:child_process')
const fs=require('node:fs')
const assert=require('node:assert/strict')
const container='slide-contract462-mysql-1'
const run=(command,args,input)=>execFileSync(command,args,{input,encoding:'utf8',maxBuffer:16*1024*1024}).trim()
assert.equal(run('docker',['inspect','--format','{{index .Config.Labels "com.docker.compose.project"}}',container]),'slide-contract462')
const sql=input=>run('docker',['exec','-i',container,'sh','-c','MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot -NB --default-character-set=utf8mb4'],input)
assert.equal(sql('SELECT institution_code FROM medical_report.deployment_identity WHERE id=1'),'CONTRACT46')
const base='19a87a3fafe4018da412ef88c26de7fea200ea45'
const old='fixture_'+Date.now(),restore=old+'_restore'
const schema=run('git',['show',base+':backend/src/main/resources/schema.sql'])
const change=fs.readFileSync('deploy/mysql/migrations/V003__contracts.sql','utf8')
assert(fs.readFileSync('backend/src/main/resources/schema.sql','utf8').replaceAll('\r','').includes(change.replaceAll('\r','').trim()))
sql('CREATE DATABASE '+old+'; CREATE DATABASE '+restore+'; USE '+old+';\n'+schema+
    "\nINSERT INTO diagnosis(source_id,source_system,diagnosis_code,diagnosis_name) VALUES('fixture','HIS','old','合成测试');")
const dump=run('docker',['exec',container,'sh','-c','MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysqldump --no-tablespaces --set-gtid-purged=OFF --single-transaction -uroot '+old])
const check=db=>sql("SELECT SHA2(CONCAT_WS('|',id,source_id,source_system,diagnosis_code,diagnosis_name,created_at,updated_at),256) FROM "+db+".diagnosis")
const tables=db=>Number(sql("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='"+db+"'"))
const hash=check(old),count=tables(old)
assert.match(hash,/^[a-f0-9]{64}$/)
console.log(base,old,count,hash)
for(let i=1;i<=2;i++){
  sql('USE '+old+';\n'+change)
  assert.equal(check(old),hash)
  assert.equal(tables(old),count+5)
  console.log('V003 run',i,tables(old),check(old))
}
sql('USE '+restore+';\n'+dump)
assert.equal(check(restore),hash)
assert.equal(tables(restore),count)
console.log('restore',restore,tables(restore),check(restore))
