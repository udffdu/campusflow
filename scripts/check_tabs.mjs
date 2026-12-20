// Optional browser pass in the isolated check_local_stack.py fixture only.
import {createRequire} from 'node:module'
const {chromium}=createRequire(new URL('../tmp/cf-ui-test/package.json',import.meta.url))('playwright-core')
if(!process.env.TEST_PW)throw Error('Run via check_local_stack.py with CF_BROWSER_TEST=1')
const browser=await chromium.launch({channel:'chrome',headless:true})
const ctx=await browser.newContext({viewport:{width:1480,height:960}})
ctx.setDefaultTimeout(8000)
const login=async(p,name)=>{
  p.on('pageerror',e=>console.error(e.message.slice(0,160)))
  await p.locator('input[autocomplete=username]').fill(name)
  await p.locator('input[type=password]').fill(process.env.TEST_PW)
  await p.locator('.login-submit').click()
  await p.locator('nav a[href="/resources"]').click()
  await p.locator('tbody tr').first().waitFor()
}
try{
  const a=await ctx.newPage()
  await a.goto('http://127.0.0.1:5173/login')
  await login(a,'admin')
  const [b]=await Promise.all([ctx.waitForEvent('page'),a.getByText('新账号窗口').click()])
  await login(b,'outsider')
  await b.reload()
  await b.locator('tbody tr').first().waitFor()
  if(await b.getByText('编辑',{exact:true}).count())throw Error('admin shared')
  await a.getByText('编辑',{exact:true}).first().click()
  await a.locator('dialog input[maxlength="100"]').fill('Browser live campus')
  await a.getByText('保存空间').click()
  await b.locator('tbody').getByText(/Browser live campus/).waitFor({timeout:6000})
  await a.getByLabel('退出登录').click()
  await a.waitForURL('**/login')
  await b.reload()
  await b.locator('tbody').getByText(/Browser live campus/).waitFor()
  console.log('PASS Chrome two tabs, distinct permissions, reload, live campus update, independent logout')
}finally{await browser.close()}
