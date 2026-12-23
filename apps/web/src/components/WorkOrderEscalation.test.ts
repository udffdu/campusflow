import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { session } from '../session'
import ManagementView from '../views/ManagementView.vue'
import WorkOrderEscalation from './WorkOrderEscalation.vue'

const route = vi.hoisted(() => ({params:{} as Record<string,string>}))
vi.mock('vue-router', () => ({ useRoute: () => route }))
const endpoint = '/api/v1/maintenance/management/work-orders'
const order = {id:'ticket',roomId:'room',status:'IN_PROGRESS',version:5,description:'维修中工单',
  faultType:'OTHER',assigneeId:'worker',createdAt:'2026-12-23T00:00:00Z'}
const overdue = {state:'OVERDUE',startedAt:'2026-12-23T01:00:00Z',dueAt:'2026-12-23T04:00:00Z'}
const record = {stage:'IN_PROGRESS',dueAt:overdue.dueAt,occurredAt:'2026-12-23T04:15:00Z',current:true}
const rights = ['maintenance.read.scope','maintenance.dispatch']
const request = vi.fn()
const wrappers: ReturnType<typeof mount>[] = []
function render() {
  const w = mount(ManagementView,{global:{stubs:{RouterLink:true}}})
  wrappers.push(w)
  return w
}
function response(body:unknown, status = 200) {
  return new Response(JSON.stringify(body),{status})
}
async function detail(escalation:unknown, status = order.status) {
  request.mockResolvedValueOnce(response({...order,status,escalation}))
  const w = render()
  await flushPromises()
  return w
}
beforeEach(() => {
  route.params = {id:order.id}
  session.user = {id:'manager',username:'test',displayName:'test',departmentId:'dept',email:null,
    roles:[],active:true,permissions:[...rights]}
  request.mockReset()
  vi.stubEnv('VITE_M3_INTEGRATION_APPROVED','true')
  vi.stubGlobal('fetch',request)
})
afterEach(() => {
  wrappers.splice(0).forEach(w => w.unmount())
  session.user = null
  vi.unstubAllEnvs()
  vi.unstubAllGlobals()
})

it('uses only the scoped page and renders server decisions without requesting individual histories', async () => {
  route.params = {}
  request.mockResolvedValueOnce(response({items:[
    {...order,escalation:{...overdue,records:[record]}},
    {...order,id:'b',escalation:{...overdue,state:'ON_TIME'}},
    {...order,id:'c',status:'COMPLETED',escalation:overdue},
    {...order,id:'d'}
  ],total:21}))
  const w = render()
  expect(w.text()).toContain('正在加载')
  await flushPromises()
  const rows = w.findAll('.notice')
  expect(rows[0]!.text()).toContain('已超时')
  expect(rows[0]!.text()).toContain('12:00:00')
  expect(rows[0]!.text()).not.toContain('升级于')
  expect(rows[1]!.text()).toContain('时限内')
  for (const r of rows.slice(2)) expect(r.text()).not.toContain('已超时')
  expect(request).toHaveBeenCalledTimes(1)
  expect(request.mock.calls[0]![0]).toBe(endpoint+'?page=0&size=20')
  request.mockResolvedValueOnce(response({items:[{...order,id:'new'}],total:21}))
  await w.findAll('button').find(b=>b.text()==='下一页')!.trigger('click')
  await flushPromises()
  expect(request.mock.calls[1]![0]).toBe(endpoint+'?page=1&size=20')
  expect(w.text()).not.toContain('已超时')
  request.mockResolvedValueOnce(response({items:[],total:0}))
  await w.get('select').setValue('PENDING_ACCEPTANCE')
  await flushPromises()
  expect(request.mock.calls[2]![0]).toBe(endpoint+'?page=0&size=20&status=PENDING_ACCEPTANCE')
  expect(w.text()).toContain('暂无符合条件')
})

it('explains unconfigured limits once without labelling any order overdue', async () => {
  route.params = {}
  const item = {...order,escalation:{state:'UNCONFIGURED',startedAt:overdue.startedAt}}
  request.mockResolvedValueOnce(response({items:[item,{...item,id:'b'}],total:2}))
  const w = render()
  await flushPromises()
  expect(w.text().match(/处理时限尚未配置/g)).toHaveLength(1)
  expect(w.text()).not.toMatch(/已超时|时限内|升级于/)
})

it('does not bring back a stale detail while recovering from a failed background refresh',async () => {
  vi.useFakeTimers({toFake:['setTimeout','clearTimeout']})
  try {
    const w = await detail({...overdue,records:[record]})
    expect(w.text()).toContain('升级于')
    request.mockResolvedValueOnce(response({code:'ACCESS_DENIED'},403))
    window.dispatchEvent(new Event('cf:refresh'))
    await vi.advanceTimersByTimeAsync(300)
    await flushPromises()
    expect(w.text()).toContain('没有操作权限')
    expect(w.text()).not.toContain('升级于')
    let finish!: (response:Response)=>void
    request.mockImplementationOnce(()=>new Promise(r=>{finish=r}))
    window.dispatchEvent(new Event('cf:refresh'))
    await vi.advanceTimersByTimeAsync(300)
    expect(w.text()).toContain('正在加载')
    expect(w.text()).not.toContain('升级于')
    finish(response({...order,escalation:{...overdue,records:[]}}))
    await flushPromises()
    expect(w.text()).toContain('尚无升级记录')
  } finally { vi.useRealTimers() }
})

it('separates prior and current rounds and never renders internal identifiers or untrusted HTML', async () => {
  const data = {...overdue, records:[
    {...record, current:false, occurredAt:'2026-12-23T00:40:00Z',dueAt:'2026-12-23T00:30:00Z'},
    {...record,recipientId:'sensitive',systemActor:'actor-secret',reason:'<img src=x>'}
  ]}
  const w = await detail(data)
  const panel = w.get('[aria-label="处理时限与升级记录"]')
  expect(panel.text()).toContain('09:00:00')
  expect(panel.text()).toContain('12:00:00')
  expect(panel.text()).toContain('上海时间')
  const rows = panel.findAll('li')
  expect(rows).toHaveLength(2)
  expect(rows[0]!.text()).toContain('08:40:00')
  expect(rows[0]!.text()).not.toContain('本轮')
  expect(rows[1]!.text()).toContain('本轮')
  expect(rows[1]!.text()).toContain('12:15:00')
  expect(panel.text()).not.toMatch(/sensitive|actor-secret|img|已送达|已读/)
  expect(panel.find('img,button,form').exists()).toBe(false)
  expect(request).toHaveBeenCalledTimes(1)
  expect(request.mock.calls[0]![0]).toBe(endpoint+'/ticket')
  expect(request.mock.calls[0]![1].body).toBeUndefined()
})

it('does not count an earlier repair escalation towards a new overdue round',async () => {
  const w = await detail({...overdue,records:[{...record,current:false}]})
  expect(w.text()).toContain('本轮已超时，尚无升级记录')
  expect(w.text()).toContain('升级于')
})
it('shows scheduled retry separately and never exposes the internal failure',async () => {
  const w = await detail({...overdue,records:[],retry:{attempts:3,retryAt:'2026-12-23T05:30:00Z',reason:'D_PRIVATE'}})
  expect(w.text()).toContain('已尝试 3 次')
  expect(w.text()).toContain('13:30:00')
  expect(w.text()).not.toMatch(/D_PRIVATE|升级于|暂无升级记录/)
})
it('keeps history after completion without an active timeout, retry or current badge',async () => {
  const w = await detail({...overdue,records:[record],retry:{attempts:1,retryAt:overdue.dueAt}},'COMPLETED')
  expect(w.text()).toContain('停止计时')
  expect(w.text()).toContain('升级于')
  expect(w.text()).not.toMatch(/已超时|本轮|待重试/)
})
it.each([
  [undefined,'时限信息暂不可用'],
  [{state:'UNCONFIGURED',startedAt:overdue.startedAt},'时限未配置'],
  [{state:'INVALID_HISTORY'},'阶段记录异常'],
  [{...overdue,dueAt:'invalid'},'时限信息暂不可用'],
  [{...overdue,state:'unknown'},'时限信息暂不可用']
] as const)('does not infer timeout or missing records from %j',async (data,expected) => {
  const w = await detail(data)
  expect(w.text()).toContain(expected)
  expect(w.text()).toContain('升级记录暂不可用')
  expect(w.text()).not.toMatch(/暂无升级记录|时限内|已超时|Invalid Date/)
})

it('distinguishes empty results from malformed history',async () => {
  const w = await detail({...overdue,state:'ON_TIME',records:[]})
  expect(w.text()).toContain('暂无升级记录')
  const second = await detail({...overdue,records:[{...record,stage:'<img src=x>'}]})
  expect(second.text()).toContain('升级记录暂不可用')
  expect(second.text()).not.toMatch(/升级于|<img/)
})
it('hides escalation information from a read-only administrator even on over-return',async () => {
  session.user!.permissions = ['maintenance.read.scope']
  session.user!.roles = ['ADMIN']
  const w = await detail({...overdue,records:[record]})
  expect(w.find('[aria-label="处理时限与升级记录"]').exists()).toBe(false)
  expect(w.text()).not.toContain('升级于')
  expect(w.text()).toContain('维修中工单')
})

it('prevents a stale response after department change and refuses inactive sessions',async () => {
  let resolve!: (response:Response)=>void
  request.mockImplementationOnce(()=>new Promise(r=>{resolve=r})).mockResolvedValueOnce(response({code:'NOT_FOUND'},404))
  const w = render()
  session.user!.departmentId = 'elsewhere'
  await flushPromises()
  resolve(response({...order,escalation:{...overdue,records:[record]}}))
  await flushPromises()
  expect(w.text()).toContain('不在授权范围')
  expect(w.text()).not.toContain('升级于')
  session.user!.active = false
  await flushPromises()
  expect(w.text()).toContain('没有管理查询权限')
  expect(request).toHaveBeenCalledTimes(2)
})

it('removes previous results on errors, retries read-only and clears on revocation',async () => {
  const w = await detail({...overdue,records:[record]})
  request.mockResolvedValueOnce(response({code:'D_UNAVAILABLE'},503))
  await w.get('button').trigger('click')
  await flushPromises()
  expect(w.text()).not.toContain('升级于')
  expect(w.text()).toContain('服务暂时不可用')
  request.mockResolvedValueOnce(response({...order,escalation:{...overdue,records:[]}}))
  await w.findAll('button').find(b=>b.text()==='重新加载')!.trigger('click')
  await flushPromises()
  expect(w.text()).toContain('尚无升级记录')
  session.user!.permissions = []
  await flushPromises()
  expect(w.findComponent(WorkOrderEscalation).exists()).toBe(false)
  expect(request).toHaveBeenCalledTimes(3)
})
