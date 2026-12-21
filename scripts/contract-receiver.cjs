// Isolated synthetic acceptance receiver. Only loopback is published by Compose.
const http = require('node:http')
const fs = require('node:fs')
const crypto = require('node:crypto')
let mode = 'confirm'
const saved = []
http.createServer(async (req, res) => {
  if (req.method === 'PUT') return res.writeHead(405).end()
  if (req.url === '/history') return res.end(JSON.stringify(saved))
  if (req.method !== 'POST') return res.writeHead(405).end()
  if (['/confirm','/reject','/disconnect','/pending'].includes(req.url)) {
    mode = req.url.slice(1)
    return res.end(mode)
  }
  const batch = req.headers['x-report-batch']
  if (!/^\d+$/.test(batch)) return res.writeHead(400).end()
  if (req.url.startsWith('/receipt/')) {
    const [, , status, variant]=req.url.split('/')
    let bytes=0
    for await (const part of req) bytes+=part.length
    const ack={batch,bytes,success:true}
    if(variant==='disconnect')return req.socket.destroy()
    if(variant==='other')ack.batch='wrong'
    if(variant==='short')ack.bytes--
    if(variant==='reject')ack.success=false
    if(variant==='missing')delete ack.bytes
    if(status.startsWith('3'))res.setHeader('Location','/receipt/200/valid')
    res.writeHead(Number(status),{'Content-Type':'application/json'})
    return res.end(variant==='empty'?'':variant==='malformed'?'{':JSON.stringify(ack))
  }
  if (req.url !== '/receive') return res.writeHead(400).end()
  const parts = []
  for await (const part of req) parts.push(part)
  const data = Buffer.concat(parts)
  if (mode === 'reject') return res.writeHead(422).end()
  if (mode === 'disconnect') return req.socket.destroy()
  fs.writeFileSync('/tmp/batch-' + batch, data)
  const hash = crypto.createHash('sha256').update(data).digest('hex')
  saved.push({batch, hash, bytes:data.length})
  if (mode === 'pending') return res.writeHead(202).end()
  res.writeHead(200, {'Content-Type':'application/json'})
  res.end(JSON.stringify({success:true,batch,bytes:data.length}))
}).listen(8765)
