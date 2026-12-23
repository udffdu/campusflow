import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { session } from '../session'
import WorkOrderEvaluation from './WorkOrderEvaluation.vue'
import MyReportsView from '../views/MyReportsView.vue'
import ManagementView from '../views/ManagementView.vue'
import MyRepairsView from '../views/MyRepairsView.vue'

const route = vi.hoisted(() => ({params:{} as Record<string,string>}))
vi.mock('vue-router', () => ({ useRoute: () => route }))
const base = '/api/v1/maintenance'
const order = {
  id:'ticket', version:5, assigneeId:'worker', reporterId:'owner', status:'COMPLETED',
  createdAt:'2026-12-23T00:00:00Z', description:'灯具损坏', faultType:'LIGHTING'
}
const evaluation = {rating:4, comment:'<img src=x>已修好', createdAt:'2026-12-23T00:00:00Z'}
const result = {id:'ticket', version:6, status:'COMPLETED', evaluation}
const respond = (body:unknown, status=200) => new Response(JSON.stringify(body), {status})
const csrf = (token='token') => respond({headerName:'X-M3-XSRF-TOKEN',token})
const request = vi.fn()
const wrappers: ReturnType<typeof mount>[] = []
const own = ['maintenance.read.own','maintenance.evaluate']
function signIn(id:string, permissions:string[]) {
  session.user = {id, username:id, displayName:id, email:null, departmentId:'d', active:true, roles:[], permissions}
}
function form() {
  const wrapper = mount(WorkOrderEvaluation, {props:{mode:'reporter',order}})
  wrappers.push(wrapper)
  return wrapper
}
function page(view: typeof MyReportsView | typeof MyRepairsView | typeof ManagementView) {
  const wrapper = mount(view, {global:{stubs:{RouterLink:true}}})
  wrappers.push(wrapper)
  return wrapper
}
beforeEach(() => {
  route.params = {id:'ticket'}
  signIn('owner', [...own])
  request.mockReset()
  vi.stubGlobal('fetch',request)
  vi.stubEnv('VITE_M3_INTEGRATION_APPROVED','true')
  vi.stubEnv('VITE_M3_EVALUATION_ENABLED','true')
})
afterEach(() => {
  wrappers.splice(0).forEach(w => w.unmount())
  session.user = null
  vi.unstubAllGlobals()
  vi.unstubAllEnvs()
})

it('keeps submission closed without an explicit rollout even for a permitted reporter', () => {
  vi.stubEnv('VITE_M3_EVALUATION_ENABLED',undefined)
  const w = form()
  expect(w.text()).toContain('暂未开放')
  expect(w.find('form').exists()).toBe(false)
  expect(request).not.toHaveBeenCalled()
})

it('does not borrow acceptance, dispatch or role permissions, and refuses self or foreign work',async () => {
  signIn('owner',['maintenance.read.own','maintenance.accept','maintenance.dispatch'])
  const w = form()
  expect(w.text()).toContain('无法评价')
  expect(w.find('form').exists()).toBe(false)
  signIn('other',own)
  await flushPromises()
  expect(w.text()).toBe('')
  signIn('owner',own)
  for (const patch of [{assigneeId:'owner'}, {assigneeId:null}, {version:0}, {status:'PENDING_ACCEPTANCE'}, {status:'IN_PROGRESS'}]) {
    await w.setProps({order:{...order,...patch}})
    expect(w.find('form').exists()).toBe(false)
  }
  expect(request).not.toHaveBeenCalled()
})

it('counts Unicode code points, requires stars and never sends an oversized comment',async () => {
  const w = form()
  await w.get('form').trigger('submit')
  expect(w.get('[role=alert]').text()).toContain('请选择')
  await w.get('input[value="5"]').setValue()
  expect(w.find('[role=alert]').exists()).toBe(false)
  await w.get('textarea').setValue('💡'.repeat(501))
  await w.get('form').trigger('submit')
  expect(w.text()).toContain('501 / 500')
  expect(w.text()).toContain('请删减 1 个字符')
  expect(w.get('button').attributes('disabled')).toBeDefined()
  expect(request).not.toHaveBeenCalled()
  await w.get('textarea').setValue('  ' + '💡'.repeat(500) + ' ')
  expect(w.text()).toContain('500 / 500')
  expect(w.get('button').attributes('disabled')).toBeUndefined()
})

it('locks double submits and retries the identical payload and key with fresh M3 CSRF',async () => {
  let reject!: (reason:Error)=>void
  request.mockResolvedValueOnce(csrf('one')).mockImplementationOnce(()=>new Promise((_,r)=>{reject=r}))
  const w = form()
  await w.get('input[value="4"]').setValue()
  await w.get('textarea').setValue('  '+evaluation.comment+'   ')
  await w.get('form').trigger('submit')
  await w.get('form').trigger('submit')
  await flushPromises()
  expect(request).toHaveBeenCalledTimes(2)
  expect(w.text()).toContain('正在提交')
  expect(w.attributes('data-live-busy')).toBe('true')
  reject(new Error('offline'))
  await flushPromises()
  expect(w.get('fieldset').attributes('disabled')).toBeDefined()
  expect(w.text()).toContain('重试原评价')
  request.mockResolvedValueOnce(csrf('two')).mockResolvedValueOnce(respond(result))
  await w.get('form').trigger('submit')
  await flushPromises()
  expect(request.mock.calls.map(call=>call[0])).toEqual([
    base+'/csrf',base+'/work-orders/ticket/evaluation',base+'/csrf',base+'/work-orders/ticket/evaluation'
  ])
  const first = request.mock.calls[1]![1]
  const next = request.mock.calls[3]![1]
  expect(JSON.parse(first.body)).toEqual({expectedVersion:5,rating:4,comment:evaluation.comment})
  expect(first.method).toBe('POST')
  expect(next.body).toBe(first.body)
  expect(first.headers['Idempotency-Key']).toBeTruthy()
  expect(next.headers['Idempotency-Key']).toBe(first.headers['Idempotency-Key'])
  expect(first.headers['X-M3-XSRF-TOKEN']).toBe('one')
  expect(next.headers['X-M3-XSRF-TOKEN']).toBe('two')
  expect(next.headers['X-CF-Tab']).toMatch(/^[0-9a-f]{32}$/)
  expect(next.headers['X-XSRF-TOKEN']).toBeUndefined()
  expect(w.emitted('refresh')).toHaveLength(1)
  expect(w.text()).toContain('已评价')
  expect(w.find('form').exists()).toBe(false)
})

it.each([
  [409,'ALREADY_EVALUATED','已有评价'],
  [409,'EVALUATION_CONFLICT','刷新核对'],
  [403,'ACCESS_DENIED','无权评价'],
  [503,'EVALUATION_STORAGE_NOT_READY','未保存'],
  [404,'NOT_FOUND','不存在']
] as const)('blocks repeated writes on %s %s',async (status,code,text) => {
  request.mockResolvedValueOnce(csrf()).mockResolvedValueOnce(respond({code,requestId:'test-ref'},status))
  const w = form()
  await w.get('input[value="1"]').setValue()
  await w.get('form').trigger('submit')
  await flushPromises()
  expect(w.get('[role=alert]').text()).toContain(text)
  expect(w.text()).toContain('test-ref')
  expect(w.text()).not.toContain('已评价')
  await w.get('form').trigger('submit')
  expect(request).toHaveBeenCalledTimes(2)
  await w.get('button').trigger('click')
  expect(w.emitted('refresh')).toHaveLength(1)
})

it('allows correction after invalid input and rejects mismatched success responses',async () => {
  request.mockResolvedValueOnce(csrf()).mockResolvedValueOnce(respond({code:'INVALID_RATING'},400))
  const w = form()
  await w.get('input[value="1"]').setValue()
  await w.get('form').trigger('submit')
  await flushPromises()
  expect(w.get('fieldset').attributes('disabled')).toBeUndefined()
  await w.get('input[value="4"]').setValue()
  request.mockResolvedValueOnce(csrf()).mockResolvedValueOnce(respond({...result,id:'other'}))
  await w.get('form').trigger('submit')
  await flushPromises()
  expect(request.mock.calls[1]![1].headers['Idempotency-Key']).not.toBe(request.mock.calls[3]![1].headers['Idempotency-Key'])
  expect(w.text()).toContain('无法确认')
  expect(w.emitted('refresh')).toBeUndefined()
})

it('clears stale data after a session change while the write is pending',async () => {
  let finish!: (r:Response)=>void
  request.mockResolvedValueOnce(csrf()).mockImplementationOnce(()=>new Promise(resolve=>{finish=resolve}))
  const w = form()
  await w.get('input[value="4"]').setValue()
  await w.get('textarea').setValue('private draft')
  await w.get('form').trigger('submit')
  await flushPromises()
  signIn('other',own)
  await flushPromises()
  finish(respond(result))
  await flushPromises()
  expect(w.emitted('refresh')).toBeUndefined()
  expect(w.text()).toBe('')
  signIn('owner',own)
  await flushPromises()
  expect((w.get('textarea').element as HTMLTextAreaElement).value).toBe('')
  expect(w.find('input:checked').exists()).toBe(false)
})

it('refreshes the reporter detail after success, escapes the comment and labels history',async () => {
  const history = [{id:'event',action:'EVALUATED',fromStatus:'COMPLETED',toStatus:'COMPLETED',
    actorId:'owner',occurredAt:evaluation.createdAt,remark:'private history text'}]
  request.mockResolvedValueOnce(respond(order)).mockResolvedValueOnce(csrf())
    .mockResolvedValueOnce(respond(result)).mockResolvedValueOnce(respond({...order,...result,history}))
  const w = page(MyReportsView)
  await flushPromises()
  await w.get('input[value="4"]').setValue()
  await w.get('textarea').setValue(evaluation.comment)
  await w.get('form').trigger('submit')
  await flushPromises()
  expect(request.mock.calls[3]![0]).toBe(base+'/work-orders/ticket')
  expect(w.text()).toContain('已评价')
  expect(w.text()).toContain(evaluation.comment)
  expect(w.text()).toContain('08:00:00')
  expect(w.text()).toContain('提交维修评价')
  expect(w.text()).not.toContain('private history text')
  expect(w.find('img').exists()).toBe(false)
  expect(w.find('form').exists()).toBe(false)
})

it('only shows full management details with dispatch permission and no worker conflict',async () => {
  const rights = ['maintenance.read.scope','maintenance.dispatch']
  signIn('manager',[...rights])
  request.mockImplementation(async()=>respond({...order,evaluation}))
  const w = page(ManagementView)
  await flushPromises()
  expect(w.text()).toContain(evaluation.comment)
  expect(w.find('form').exists()).toBe(false)
  session.user!.permissions = ['maintenance.read.scope']
  await flushPromises()
  expect(w.text()).not.toContain(evaluation.comment)
  signIn('worker',rights)
  await flushPromises()
  expect(w.text()).toContain('4 分')
  expect(w.text()).not.toContain(evaluation.comment)
})

it('restricts worker detail to a score even if the server over-returns',async () => {
  signIn('worker',['maintenance.repair'])
  request.mockResolvedValueOnce(respond({...order,evaluation}))
  const w = page(MyRepairsView)
  await flushPromises()
  expect(w.text()).toContain('4 分')
  expect(w.text()).not.toContain(evaluation.comment)
  expect(w.get('[aria-label="维修服务评价"]').find('time').exists()).toBe(false)
  expect(w.find('form').exists()).toBe(false)
})

it('does not send the draft if the account changes during the CSRF request', async () => {
  let finish!: (r:Response)=>void
  request.mockImplementationOnce(()=>new Promise(resolve=>{finish=resolve}))
  const w = form()
  await w.get('input[value="4"]').setValue()
  await w.get('form').trigger('submit')
  signIn('other',own)
  await flushPromises()
  finish(csrf())
  await flushPromises()
  expect(request).toHaveBeenCalledTimes(1)
  expect(request.mock.calls[0]![1].signal.aborted).toBe(true)
  expect(w.text()).toBe('')
})

it('rejects stale results after navigating to another order and resets input',async () => {
  let finish!: (r:Response)=>void
  request.mockResolvedValueOnce(csrf()).mockImplementationOnce(()=>new Promise(resolve=>{finish=resolve}))
  const w = form()
  await w.get('input[value="4"]').setValue()
  await w.get('form').trigger('submit')
  await flushPromises()
  await w.setProps({order:{...order,id:'next'}})
  finish(respond(result))
  await flushPromises()
  expect(w.emitted('refresh')).toBeUndefined()
  expect(w.text()).not.toContain(evaluation.comment)
  expect(w.find('input:checked').exists()).toBe(false)
})

it('renews expired M3 CSRF for the same score-only submission',async () => {
  request.mockResolvedValueOnce(csrf('expired')).mockResolvedValueOnce(respond({code:'CSRF_INVALID'},403))
    .mockResolvedValueOnce(csrf('new')).mockResolvedValueOnce(respond({...result,evaluation:{...evaluation,comment:null}}))
  const w = mount(WorkOrderEvaluation, {attachTo:document.body, props:{mode:'reporter',order}})
  wrappers.push(w)
  await w.get('input[value="4"]').setValue()
  await w.get('textarea').setValue('   ')
  await w.get('form').trigger('submit')
  await flushPromises()
  expect(w.get('[role=alert]').text()).toContain('安全令牌已失效')
  const button = w.get<HTMLButtonElement>('button[type="submit"]')
  expect(button.text()).toBe('重试原评价')
  expect(button.element.disabled).toBe(false)
  button.element.click()
  await flushPromises()
  expect(request).toHaveBeenCalledTimes(4)
  const retry = request.mock.calls[3]![1]
  expect(retry.headers['X-M3-XSRF-TOKEN']).toBe('new')
  expect(retry.headers['Idempotency-Key']).toBe(request.mock.calls[1]![1].headers['Idempotency-Key'])
  expect(JSON.parse(retry.body)).toEqual({expectedVersion:5,rating:4,comment:''})
  expect(w.text()).toContain('已评价')
  expect(w.find('form').exists()).toBe(false)
})

it('abandons the draft if the current account loses its evaluation permission',async () => {
  const w = form()
  await w.get('input[value="2"]').setValue()
  await w.get('textarea').setValue('private')
  session.user!.permissions = ['maintenance.read.own']
  await flushPromises()
  expect(w.find('form').exists()).toBe(false)
  expect(w.text()).toContain('无法评价')
  session.user!.permissions = [...own]
  await flushPromises()
  expect((w.get('textarea').element as HTMLTextAreaElement).value).toBe('')
  expect(w.find('input:checked').exists()).toBe(false)
  expect(request).not.toHaveBeenCalled()
})

it('signals session expiry without offering a new write',async () => {
  const expired = vi.fn()
  window.addEventListener('session-expired',expired)
  try {
    request.mockResolvedValueOnce(csrf()).mockResolvedValueOnce(respond({code:'UNAUTHENTICATED'},401))
    const w = form()
    await w.get('input[value="2"]').setValue()
    await w.get('form').trigger('submit')
    await flushPromises()
    expect(expired).toHaveBeenCalledOnce()
    expect(w.text()).toContain('登录已失效')
    expect(w.find('button[type="submit"]').exists()).toBe(false)
  } finally {
    window.removeEventListener('session-expired',expired)
  }
})

it('does not mark completed list items as awaiting evaluation without an explicit signal',async () => {
  route.params = {}
  request.mockResolvedValueOnce(respond({items:[order],total:1,page:0,size:20}))
  const w = page(MyReportsView)
  await flushPromises()
  expect(w.text()).toContain('已完成')
  expect(w.text()).not.toContain('待评价')
  expect(w.text()).not.toContain('已评价')
  expect(request).toHaveBeenCalledTimes(1)
})
