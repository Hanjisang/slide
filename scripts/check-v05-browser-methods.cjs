const { chromium } = require('playwright')
const assert = require('node:assert/strict')

async function main() {
  const origin = process.env.SLIDE_CHECK_URL || 'http://127.0.0.1:28088'
  const browser = await chromium.launch()
  try {
    const page = await browser.newPage()
    const calls = []
    page.on('request', (request) => {
      const url = new URL(request.url())
      if (url.origin === origin && url.pathname.startsWith('/api/')) {
        calls.push({ method: request.method(), path: url.pathname })
      }
    })
    await page.goto(origin + '/login')
    await page.getByRole('button', { name: '登录', exact: true }).click()
    await page.waitForURL('**/dashboard')
    await page.goto(origin + '/medical-data')
    const synthetic = page.getByRole('row').filter({ hasText: 'Synthetic V05' }).first()
    await synthetic.getByRole('button', { name: '编辑' }).click()
    const saved = page.waitForResponse((response) => /\/api\/medical-data\/PATIENT\/\d+$/.test(response.url()))
    await page.getByRole('dialog').getByRole('button', { name: '保存并校验' }).click()
    const response = await saved
    assert.equal(response.request().method(), 'POST')
    assert.equal(response.status(), 200)
    assert.equal((await response.json()).code, 0)
    assert.equal(calls.filter((call) => call.method === 'PUT').length, 0)
    console.log(JSON.stringify({ total: calls.length, put: 0, methods: [...new Set(calls.map((call) => call.method))],
      verified: 'medical data edit returned 200' }))
  } finally {
    await browser.close()
  }
}

main().catch((error) => { console.error(error); process.exitCode = 1 })
