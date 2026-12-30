import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { readFileSync } from 'node:fs'

// Keep negative probes and observations. Only remove the matching expression,
// never exempt a whole application file or the rest of the same line.
function violation(path, source) {
  let text = source
  if (path.endsWith('/config/RejectPutFilter.java'))
    text = text.replace('"PUT".equalsIgnoreCase(request.getMethod())', '')
  if (path.endsWith('/config/RejectPutFilterTest.java'))
    text = text.replace('new String[]{"PUT", "POST"}', '').replace('"PUT".equals(method)', '')
  if (/^scripts\/(check-|contract-receiver)/.test(path)) {
    text = text.replace(/\.method === 'PUT'|405,'PUT'|-eq 'PUT'|'PUT' -in/g, '')
    if (path === 'scripts/check-v05-post-business.ps1' && text.includes('$put.StatusCode -ne 405'))
      text = text.replace('$put=Invoke-WebRequest "$base$path" -Method Put ', '')
  }
  const forbidden = /@(?:[\w.]+\.)?PutMapping\b|\b(?:MethodPut|PutObjectRequest|UploadPartRequest|put_?object|makeBucket|removeObject|proxy_method|X-HTTP-Method-Override|X-Method-Override)\b|\b(?:RequestMethod|HttpMethod|HttpVerb)\s*\.\s*PUT\b|["'\x60]\s*PUT\s*["'\x60]|(?:-Method\s+|-X\s*|--request[= ]+)\s*PUT\b|^\s*put\s*:/im
  if (forbidden.test(text)) return true
  // Java Map.put and ByteBuffer.put are not HTTP calls.
  if (path.endsWith('.java'))
    return /\bPUT\s*\(|\b(?:RestTemplate|RestClient|WebClient|HttpClient)\s+(\w+)\b[\s\S]*?\b\1\s*\.\s*put\s*\(/.test(text) || /\b\w*(?:client|http|resttemplate|request|rest|router|route|webtestclient|builder|api)\s*\.\s*put\s*\(/i.test(text)
  return /\.\s*put\s*\(|\b(?:curl\s+PUT|def\s+do_PUT|http\.MethodPut)\b/i.test(text)
}

for (const [path, sample] of [
  ['A.java', '@PutMapping("/x")'], ['A.java', 'builder.PUT(body)'],
  ['A.java', 'restTemplate.put(url, body)'], ['a.ts', 'client.put(url)'],
  ['a.vue', 'fetch(url, {method:"PUT"})'], ['a.py', '@app.put("/")'],
  ['a.go', 'http.NewRequest(http.MethodPut, url, body)'],
  ['nginx.conf', 'proxy_method PUT;'], ['a.sh', 'curl -X PUT /']
]) assert.ok(violation(path, sample), sample)
assert.ok(!violation('A.java', 'data.put("a", value)'))

const paths = execFileSync('git', ['ls-files', '-z'], {encoding:'utf8'}).split('\0')
for (const path of paths) {
  if (!path || path === 'scripts/check-http-methods.mjs' || path === 'scripts/check-v05-release-static.ps1') continue
  if (!/^(backend|frontend|go-parser|slide-worker|deploy|scripts)\//.test(path) && path.includes('/')) continue
  if (!/\.(java|kt|[cm]?[jt]sx?|vue|py|go|conf|ya?ml|xml|properties|sh|ps1|bat|html|json|http)$|Dockerfile/i.test(path)) continue
  if (violation(path, readFileSync(path, 'utf8'))) {
    console.error('Forbidden HTTP method or storage write in ' + path)
    process.exitCode = 1
  }
}
