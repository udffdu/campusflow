import { createHash,randomUUID } from 'node:crypto'
import { invoke,permissions } from './plugin.mjs'
import { interpret, modelConfig } from './dialog.mjs'
import { desktopBridge } from './desktop.mjs'

class Problem extends Error {}
function client(targets,cookie,origin){
  async function call(path,options={}){
    const target=targets.find(([prefix])=>path.startsWith(prefix))[1]
    const response=await fetch(target+path,{redirect:'error',signal:AbortSignal.timeout(8000),...options,
      headers:{cookie,origin,...options.headers}})
    const data=await response.json().catch(()=>null)
    if(!response.ok)throw new Problem(response.status===401?'登录过期，请重新登录。':response.status===403?'没有权限或会话已失效。':data?.message||'服务未完成请求，请检查业务页面。')
    return {data,response}
  }
  return {
    get:async path=>(await call(path)).data,
    async submit({path,body,key}){
      const m1=path.startsWith('/api/m1/'),m3=path.startsWith('/api/v1/maintenance/')
      const {data,response}=await call(m1?'/api/m1/v1/csrf':m3?'/api/v1/maintenance/csrf':'/api/v1/auth/csrf')
      const headers={[m1?'X-M1-CSRF-Token':m3?'X-M3-XSRF-TOKEN':'X-XSRF-TOKEN']:data.token}
      const name=m3?'M3-XSRF-TOKEN':'XSRF-TOKEN'
      const pair=response.headers.getSetCookie().find(v=>v.startsWith(name+'='))
      if(pair)headers.cookie=cookie.split('; ').filter(v=>!v.startsWith(name+'=')).concat(pair.split(';')[0]).join('; ')
      if(body)headers['Content-Type']='application/json'
      if((m1&&body)||m3)headers['Idempotency-Key']=key
      const result=(await call(path,{method:'POST',headers,body:JSON.stringify(body)})).data
      const record=result?.application??result
      if(!record?.id)throw Error()
      return '操作成功 · '+record.id+'\n'+(m3?'请在「本人报修」查看进度。':m1?'请在「我的预约」查看。':'请在「教室申请」查看审批或释放进度。')
    }
  }
}

export function assistant(targets,env,refresh){
  const states=new Map()
  const bridge=desktopBridge()
  return async function handle(req,res,cookie,tab){
    const origin=req.headers.origin
    const desktop=req.url==='/api/agent/desktop'
    if(req.method!=='POST'||req.headers['content-type']!=='application/json')return res.writeHead(403).end()
    if(desktop){
      if(origin||req.headers['x-cf-desktop']!=='1'||req.headers.host!=='127.0.0.1:5173'||
          !['127.0.0.1','::ffff:127.0.0.1'].includes(req.socket.remoteAddress))return res.writeHead(403).end()
    }else if(!tab||!cookie.includes('CF_SESSION=')||!['http://127.0.0.1:5173','http://localhost:5173'].includes(origin)
      ||origin!=='http://'+req.headers.host)return res.writeHead(403).end()
    let input
    try{
      let raw=''
      for await(const part of req.setEncoding('utf8')){raw+=part;if(raw.length>2048)throw Error()}
      input=JSON.parse(raw)
      if(!input||(!desktop&&(typeof input.text!=='string'||input.text.length>500)))throw Error()
    }catch{return res.writeHead(400).end()}
    if(desktop)return bridge.desktop(req,res,input)
    let id=createHash('sha256').update(tab+cookie.split('; ').find(c=>c.startsWith('CF_SESSION='))).digest('hex')
    const {get,submit}=client(targets,cookie,origin)
    let relay
    if(input.desktop){
      if(input.desktop==='pair')await get('/api/v1/auth/me')
      relay=bridge.browser(id,res,input)
      if(!relay)return
      id=relay.id
      input=relay.input
    }
    for(const [k,s] of states)if(!s.busy&&s.until<Date.now())states.delete(k)
    if(states.size>500)return res.writeHead(429).end()
    const s=states.get(id)??{flow:{}}
    if(s.busy)return res.writeHead(409).end()
    s.busy=true;s.until=Date.now()+900000;states.set(id,s)
    res.writeHead(200,{'Content-Type':'text/event-stream; charset=utf-8','Cache-Control':'no-store','X-Accel-Buffering':'no'})
    const emit=data=>{if(!res.destroyed)res.write('data: '+JSON.stringify(data)+'\n\n')}
    const progress=status=>emit({status})
    let options=[],confirmation
    const choose=(field,label,entries)=>{
      s.choices={field,entries:entries.slice(0,20)}
      options=s.choices.entries.map(([,text],i)=>({text,value:String(i+1)}))
      return label+(entries.length>20?' 仅显示前 20 项。':'')
    }
    const prepare=(label,path,body)=>{
      confirmation=randomUUID()
      s.pending={label,path,body,key:confirmation,until:Date.now()+120000}
      return label+'\n请核对以上信息，2 分钟内点击确认。'
    }
    async function respond(){
      const user=await get('/api/v1/auth/me')
      if(!user?.id||!Array.isArray(user.permissions))throw new Problem('请重新登录。')
      const text=input.text.trim()
      if(input.confirm){
        const p=s.pending
        if(!p||p.key!==input.confirm||p.until<Date.now())return '确认已失效，请重新发起操作。'
        const action=s.flow.action
        s.pending=null;s.flow={};s.choices=null
        if(input.discard)return '已放弃本次操作，未提交。'
        if(!user.permissions.includes(permissions[action]))return '权限已变化，请重新查询。'
        progress('正在提交…')
        const message=await submit(p)
        refresh()
        return message
      }
      if(/^(重置|放弃|取消|重新开始)$/.test(text)){
        s.flow={};s.pending=null;s.choices=null
        return '已清除当前操作。'
      }
      if(s.pending&&/^(确认|好的|是|确定)/.test(text)){
        confirmation=s.pending.key
        return s.pending.label+'\n请点击下方按钮确认。'
      }
      s.pending=null
      const index=text.match(/^第?(\d{1,2})[个项]?$/)
      if(index&&s.choices){
        const entry=s.choices.entries[Number(index[1])-1]
        if(!entry)return '请选择列表中的序号。'
        if(s.choices.field==='slot'){
          s.flow.start=entry[0].start;s.flow.end=entry[0].end
          delete s.flow.findSlots;delete s.flow.seat
        }else s.flow[s.choices.field]=entry[0]
      }else{
        if(/密码|签到码|私钥|token|api[_ -]?key/i.test(text))return '不要在对话中发送敏感信息，请使用对应业务页面。'
        if(/审批通过|帮我审批|驳回|派单/.test(text))return '助手暂不办理审批或派单，请使用相应管理页面。'
        const settings=relay?{}:env
        progress(modelConfig(settings)?(env.AGENT_PROVIDER==='bailian'?'百炼':'DeepSeek')+' 正在理解需求…':'正在本地解析…')
        s.flow=await interpret(text,s.flow,settings,progress,source=>emit({source}))
      }
      s.choices=null
      const f=s.flow
      if(f.action==='unsupported')return '当前工单接口不支持取消。'
      if(['orders','report'].includes(f.action)&&env.VITE_M3_INTEGRATION_APPROVED!=='true')return '报修入口尚未开放。'
      if(f.day&&(!Number.isFinite(Date.parse(f.day))||new Date(f.day).toISOString().slice(0,10)!==f.day)){delete f.day;return '日期无效，请重新输入。'}
      if([f.start,f.end].some(t=>t&&!/^(?:[01]\d|2[0-3]):[0-5]\d$/.test(t)))return '请输入有效时间。'
      progress('正在核对权限与业务数据…')
      return invoke({user,flow:f,get,choose,prepare,progress})
    }
    try{
      const answer=await respond()
      const ticket=confirmation?{key:confirmation,label:s.pending.label,until:s.pending.until}:undefined
      relay?.finish?.([answer,...options.map(o=>o.value+' · '+o.text),ticket?'尚未提交。若桌面审批不可用，可在配对网页确认。':''].filter(Boolean).join('\n'),ticket)
      for(const delta of answer.match(/[\s\S]{1,10}/gu)??[]){
        if(res.destroyed)break
        emit({delta})
        await new Promise(done=>setTimeout(done,18))
      }
      emit({options,confirmation})
    }catch(e){
      relay?.finish?.(e instanceof Problem?e.message:'服务暂不可用，请核对网页记录。')
      emit({delta:e instanceof Problem?e.message:'服务暂时不可用。如刚才已提交，请先查本人记录，避免重复操作。'})
    }finally{s.busy=false;res.end()}
  }
}
