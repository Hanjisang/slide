const fs=require('fs')
const http=require('http')
const {createHash}=require('node:crypto')
const {randomUUID}=require('node:crypto')
const counts=new Map()
const partials=new Map()
const uploads=new Map()
const sha256=bytes=>createHash('sha256').update(bytes).digest('hex')
async function transfer(req,res,id,action,index){
  const result=(status,data)=>res.writeHead(status,{'Content-Type':'application/json'}).end(JSON.stringify({code:status===200?0:status,data}))
  if(req.method==='POST'&&id==='init'){
    const chunks=[]
    for await(const bytes of req)chunks.push(bytes)
    const {totalBytes,chunkSize}=JSON.parse(Buffer.concat(chunks))
    if(!Number.isSafeInteger(totalBytes)||totalBytes<=0||totalBytes>32*1024*1024||!Number.isSafeInteger(chunkSize)||chunkSize<=0)return result(400,{})
    const uploadId=randomUUID()
    uploads.set(uploadId,{totalBytes,chunkSize,parts:new Map()})
    return result(200,{uploadId})
  }
  const upload=uploads.get(id)
  if(!upload)return result(404,{})
  if(req.method==='GET'&&action==='status')return result(200,{uploadedChunks:[...upload.parts.keys()]})
  if(req.method==='POST'&&action==='chunks'&&/^\d+$/.test(index)){
    const part=Number(index)
    const offset=part*upload.chunkSize
    if(offset>=upload.totalBytes)return result(400,{})
    const chunks=[]
    for await(const bytes of req)chunks.push(bytes)
    const payload=Buffer.concat(chunks)
    if(payload.length!==Math.min(upload.chunkSize,upload.totalBytes-offset)||sha256(payload)!==req.headers['x-chunk-sha256'])return result(400,{})
    if(upload.parts.has(part)&&!upload.parts.get(part).equals(payload))return result(409,{})
    upload.parts.set(part,payload)
    return result(200,{})
  }
  if(req.method==='POST'&&action==='complete'){
    const expected=Math.ceil(upload.totalBytes/upload.chunkSize)
    if(upload.parts.size!==expected)return result(409,{})
    const payload=Buffer.concat(Array.from({length:expected},(_,i)=>upload.parts.get(i)))
    return result(200,{remoteSha256:sha256(payload)})
  }
  return result(405,{})
}
http.createServer(async (req,res)=>{
  const [mode,receipt]=req.url.split('/').filter(Boolean)
  if(mode==='resumable'){
    try { await transfer(req,res,...req.url.split('/').filter(Boolean).slice(1)) }
    catch { res.writeHead(400).end() }
    return
  }
  if(req.method==='GET'){
    if(mode==='count'){res.end(String(counts.get(receipt)||0));return}
    if(mode==='state'&&/^partial-[a-f0-9]{32}$/.test(receipt)){
      const filename='/tmp/accepted-'+receipt
      const digest=fs.existsSync(filename)?createHash('sha256').update(fs.readFileSync(filename)).digest('hex'):null
      res.setHeader('Content-Type','application/json')
      res.end(JSON.stringify({...partials.get(receipt),complete:counts.get(receipt)||0,sha256:digest}))
      return
    }
    res.writeHead(404).end();return
  }
  if(req.method!=='POST'||!/^(?:(?:partial|hold)-[a-f0-9]{32}|hold|normal)$/.test(mode)){res.writeHead(400).end();return}
  if(mode.startsWith('partial-')&&!partials.has(mode)){
    const state={bytes:0,expected:Number(req.headers['content-length']),closed:false}
    partials.set(mode,state)
    req.once('readable',()=>{
      // Keep the first request demonstrably incomplete until the sender dies.
      state.bytes=req.read(4096)?.length||0
    })
    req.socket.once('close',()=>{state.closed=true})
    return
  }
  const chunks=[]
  req.on('data',part=>chunks.push(part))
  req.on('end',()=>{
    fs.writeFileSync('/tmp/accepted-'+mode, Buffer.concat(chunks))
    counts.set(mode,(counts.get(mode)||0)+1)
    const ack=()=>res.end(JSON.stringify({success:true,batch:req.headers['x-report-batch'],bytes:fs.statSync('/tmp/accepted-'+mode).size}))
    if(mode.startsWith('hold')){setTimeout(ack,60000);return}
    ack()
  })
}).listen(8080)
