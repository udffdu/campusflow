import {createRequire} from 'node:module'
import assert from 'node:assert/strict'
import * as plugin from '../plugins/campusflow-dsh/index.mjs'
const {chromium}=createRequire(new URL('../tmp/cf-ui-test/package.json',import.meta.url))('playwright-core')
if(!process.env.TEST_PW)throw Error('Run via check_desktop.py')
const require=createRequire(process.env.LOCALAPPDATA+'/ai.deepseek.dsh.desktop/node/node_modules/@deepseek-ai/dsh/package.json')
const {Context}=require('@deepseek-ai/cordis')
const ctx=new Context()
for(const part of ['dsh-session-projection','dsh-system-prompt','dsh-tools','dsh-user-approval'])ctx.plugin(require('@deepseek-ai/'+part).default)
ctx.plugin(plugin)
await new Promise(r=>setImmediate(r))
const tool=ctx.tools.get('campusflow')
assert.ok(tool)
let answer='unavailable',prompt
ctx.approval.request=async req=>{prompt=req.reason;return typeof answer==='function'?answer():answer}
const original=globalThis.fetch
globalThis.fetch=(url,opts)=>original(String(url).replace('127.0.0.1:5173/','127.0.0.1:15173/'),opts)
const call=(text,id='test')=>tool.execute({text},{agent:{id},signal:AbortSignal.timeout(30000)})
const browser=await chromium.launch({channel:'chrome',headless:true})
try{
  const page=await browser.newPage()
  page.setDefaultTimeout(10000)
  await page.goto('http://127.0.0.1:15173/login')
  await page.locator('input[autocomplete=username]').fill('desktoptest')
  await page.locator('input[type=password]').fill(process.env.TEST_PW)
  await page.locator('.login-submit').click()
  await page.locator('.assistant .launcher').click()
  const chat=page.locator('.assistant')
  await chat.getByText('连接 DSH',{exact:true}).click()
  const code=(await call('连接')).match(/[A-F0-9]{12}/)[0]
  await chat.locator('.bridge input').fill(code)
  await chat.getByText('授权连接').click()
  await chat.getByText(/已连接。/).waitFor()
  assert.match(await call('我的预约','different'),/配对码/)
  const ask=async(text,expect)=>{
    const result=await call(text)
    assert.match(result,expect)
    console.log('OK',text)
  }
  await ask('帮我预约座位',/哪天/)
  await ask('明天上午十点到十一点 A101',/候选/)
  await ask('1',/尚未提交/)
  assert.match(prompt,/预约座位.*A101/s)
  await ask('确认',/尚未提交/)
  answer='allowed-once'
  await ask('确认',/操作成功/)
  await chat.getByText(/操作成功/).waitFor()
  await ask('我的预约',/已预约/)
  await ask('我的申请',/暂时没有/)
  answer='rejected'
  await ask('报修 A101 空调坏了',/已放弃/)
  await ask('我的工单',/暂时没有/)
  answer='unavailable'
  await ask('报修 A101 空调坏了',/尚未提交/)
  await chat.getByText('放弃',{exact:true}).click()
  await chat.getByText(/已放弃/).waitFor()
  await ask('我的工单',/暂时没有/)
  // The browser wins. A late desktop approval must not submit again.
  answer=async()=>{
    await chat.getByText('确认执行').click()
    await chat.getByText(/操作成功/).waitFor()
    return 'allowed-once'
  }
  await ask('报修 A101 空调坏了',/已处理/)
  assert.equal((await call('我的工单')).match(/空调坏了/g)?.length,1)
  await chat.getByRole('button',{name:'断开 DSH',exact:true}).click()
  await chat.getByText('我的预约',{exact:true}).click()
  await chat.getByText(/已预约/).waitFor()
  await ask('我的预约',/失效/)
}finally{await browser.close()}
