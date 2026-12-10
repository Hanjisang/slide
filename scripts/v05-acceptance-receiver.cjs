const fs=require('fs')
const http=require('http')
const counts=new Map()
http.createServer((req,res)=>{
  const mode=req.url.split('/').filter(Boolean)[0]
  if(req.method==='GET'){res.end(String(counts.get(req.url.split('/').pop())||0));return}
  if(req.method!=='POST'||!/^(?:hold(?:-[a-f0-9]{32})?|normal)$/.test(mode)){res.writeHead(400).end();return}
  const chunks=[]
  req.on('data',part=>chunks.push(part))
  req.on('end',()=>{
    fs.writeFileSync('/tmp/accepted-'+mode, Buffer.concat(chunks))
    counts.set(mode,(counts.get(mode)||0)+1)
    if(mode.startsWith('hold')){setTimeout(()=>res.end('accepted'),60000);return}
    res.end('accepted')
  })
}).listen(8080)
