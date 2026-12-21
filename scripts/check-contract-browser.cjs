const {chromium}=require('playwright')
const fs=require('node:fs')
const assert=require('node:assert/strict')
const cfg=Object.fromEntries(fs.readFileSync(process.argv[2],'utf8').trim().split(/\r?\n/).map(l=>l.split('=')))
assert.equal(cfg.INSTITUTION_CODE,'CONTRACT46')
async function run(){
 const browser=await chromium.launch()
 try{
  const page=await browser.newPage({viewport:{width:1680,height:1024}})
  const rc=cfg.AT_SLIDE_CACHE_VOLUME==='slide-rc230_cache'
  const origin=rc?'http://127.0.0.1:29098':'http://127.0.0.1:28998'
  const dir=rc?fs.mkdtempSync(require('node:path').join(require('node:os').tmpdir(),'rc2-browser-')):'docs/contract-evidence'
  const methods={}
  page.on('request',r=>{methods[r.method()]=(methods[r.method()]||0)+1})
  page.on('pageerror',e=>console.error(e.message))
  const shot=async name=>{
   await page.waitForTimeout(400)
   await page.screenshot({path:dir+'/'+name+'.png'})
  }
  await page.goto(origin+'/login')
  await page.getByPlaceholder('密码').fill(cfg.BOOTSTRAP_ADMIN_PASSWORD)
  await page.getByRole('button',{name:'登录'}).click()
  await page.waitForURL('**/dashboard')
  await page.goto(origin+'/quality?tab=cleaning')
  await page.getByText('编码未匹配',{exact:true}).first().waitFor()
  await shot('rules')
  const rule=page.getByRole('row').filter({hasText:'去除首尾空格'}).first()
  await rule.getByText('编辑',{exact:true}).click()
  await page.getByRole('button',{name:'保存规则'}).click()
  await page.getByText('规则版本已保存').waitFor()
  await rule.getByText('版本',{exact:true}).click()
  await page.getByText(/"revision": [2-9]/).first().waitFor()
  await shot('revision')
  await page.keyboard.press('Escape')
  await page.getByRole('row').filter({hasText:'通过'}).first().getByText('原始与转换对照').click()
  await page.getByText('清洗转换结果',{exact:true}).waitFor()
  await shot('compare')
  await page.goto(origin+'/reports?tab=progress')
  await page.getByText('执行历史',{exact:true}).first().waitFor()
  await shot('progress')
  const download=page.waitForEvent('download')
  await page.getByRole('row').filter({hasText:'定时导出'}).first().getByRole('button',{name:'下载',exact:true}).click()
  await (await download).saveAs(dir+'/scheduled.csv')
  await page.getByRole('row').filter({hasText:'disconnect'}).first().getByText('执行历史').click()
  await page.getByText('NETWORK',{exact:true}).first().waitFor()
  await shot('attempts')
  assert(!methods.PUT)
  console.log(methods)
 }finally{await browser.close()}
}
run().catch(e=>{console.error(e);process.exitCode=1})
