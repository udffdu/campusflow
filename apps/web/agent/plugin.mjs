import { Context } from '@deepseek-ai/cordis'
import Tools, { defineTool } from '@deepseek-ai/dsh-tools'
import {SessionDataService} from '@deepseek-ai/dsh-session-data'
import Projections from '@deepseek-ai/dsh-session-projection'
import SystemPrompt from '@deepseek-ai/dsh-system-prompt'
import { AsyncLocalStorage } from 'node:async_hooks'

// Only authenticated turns receive a capability. No credentials in tool arguments.
const turn = new AsyncLocalStorage()
export const permissions = {
  seats:'seats.availability.read', history:'seats.reservations.read.own',
  cancelSeat:'seats.reservations.create', applyRoom:'rooms.apply',
  applications:'rooms.read', withdraw:'rooms.apply',
  report:'maintenance.report', orders:'maintenance.read.own'
}
export const name = 'campusflow'
export const inject = ['tools']
export function apply(ctx) {
  for (const action of Object.keys(permissions)) {
    ctx.tools.register(defineTool({
      name:'campus_'+action, description:'查询或准备当前会话操作 '+action+'，写入须另行确认',
      parameters:{}, output:{schema:{type:'string'},render:(_,text)=>[{type:'text',text}]},
      async execute(){
        const request=turn.getStore()
        if(!request || !request.user.permissions.includes(permissions[action])) return '当前账号没有这项权限。'
        return run(action,request)
      }
    }))
  }
}

// Embedded Cordis host. No filesystem, shell or general HTTP tools.
const host = new Context()
for(const plugin of [SessionDataService,Projections,SystemPrompt,Tools,{name,inject,apply}])host.plugin(plugin)
const ready=new Promise(resolve=>setImmediate(resolve))
export async function invoke(request){
  await ready
  const tool=host.tools.registered('campus_'+request.flow.action)
  return tool ? turn.run(request,()=>tool.execute({})) : '可以帮你查询或预约座位、申请教室、报修，也能查询本人记录。'
}

const seats='/api/m1/v1', rooms='/api/v1/room-applications', orders='/api/v1/maintenance/work-orders'
const labels={CONFIRMED:'已预约',CANCELLED:'已取消',COMPLETED:'已完成',CHECKED_IN:'已签到',NO_SHOW:'未签到',DISRUPTED:'已中断',PENDING:'待审批',PROCESSING:'处理中',APPROVED:'已批准',REJECTED:'已驳回',EXPIRED:'已过期',CONFLICT:'资源冲突',RELEASING:'释放中',PENDING_DISPATCH:'待派单',ASSIGNED:'已派单',IN_PROGRESS:'维修中',PENDING_ACCEPTANCE:'待验收'}
const time=s=>new Date(Date.parse(s)+28800000).toISOString().slice(5,16).replace('T',' ')
const period=x=>time(x.startAt)+'–'+time(x.endAt).slice(-5)
const normalize=s=>s.toLowerCase().replace(/[\s-]/g,'')
async function run(action,{flow:f,get,choose,prepare,progress,user}){
  if(action==='orders'||action==='applications'||action==='withdraw'||action==='history'||action==='cancelSeat'){
    const m1=action==='history'||action==='cancelSeat'
    const url=m1?seats+'/reservations?size=20':action==='orders'?orders+'?page=0&size=20':rooms+'?view=mine&status=&page=0&size=20'
    const {items}=await get(url)
    const describe=x=>(m1?period(x)+' · 预约 '+x.id.slice(0,8):action==='orders'?x.description.slice(0,38)+' · '+x.id.slice(0,8):x.roomName+' '+x.title+' '+period(x))+' · '+(!m1&&x.status==='CANCELLED'?'已撤销':labels[x.status]??x.status)
    if(action==='withdraw'||action==='cancelSeat'){
      const list=items.filter(x=>m1?x.status==='CONFIRMED'&&Date.parse(x.startAt)>Date.now():['PENDING','PROCESSING','APPROVED'].includes(x.status))
      if(!list.length)return '最近 20 条中没有可选记录，请到对应页面查看详情。'
      const selected=list.find(x=>x.id===f.record)
      if(!selected)return choose('record','请选择要取消的记录。',list.map(x=>[x.id,describe(x)]))
      if(!m1&&!f.reason)return '请说明撤销原因，例如「原因：活动延期」。'
      return prepare('取消 '+describe(selected)+(m1?'':'\n原因：'+f.reason), (m1?seats+'/reservations':rooms)+'/'+selected.id+'/cancel',m1?undefined:{expectedVersion:selected.version,comment:f.reason})
    }
    return items.length?'本人最近记录（最多 20 条）\n'+items.map(describe).join('\n'):'暂时没有相关记录。'
  }

  const booking=action!=='report'
  if(booking&&!f.day)return '哪天使用？可以说「明天」或输入 YYYY-MM-DD。'
  if(booking&&!f.findSlots&&(!f.start||!f.end))return '请告诉我起止时间（上海时间），例如 14:00 到 16:00。'
  if(booking&&f.end<=f.start){delete f.end;return '结束时间要晚于开始时间，请重新输入同一天的时间段。'}
  if(action==='applyRoom'&&!f.count)return '预计多少人参加？例如「20 人」。'
  if(action==='applyRoom'&&!f.purpose)return '请说明用途，例如「用途：班会」。'
  const seatOnly=action==='seats'&&!user.permissions.includes('spaces.read')
  const all=[]
  for(let page=0;page<30;page++){
    const data=await get(seatOnly?seats+'/rooms?page='+page+'&size=20':'/api/v1/resources?type=ROOM&page='+page+'&size=100')
    all.push(...data.items)
    if(!data.items.length||all.length>=data.total)break
  }
  const available=all.filter(x=>seatOnly||x.effectiveActive&&(action==='seats'?(x.bookingScope==='CAMPUS'||x.departmentId===user.departmentId):x.departmentId===user.departmentId&&(!f.count||x.capacity>=f.count)))
  if(!available.length)return '没有找到符合条件的启用教室，请核对空间、院系与容量。'
  let room=available.find(x=>x.id===f.room)
  if(!room){
    const [buildings,campuses]=seatOnly?[new Map(),new Map()]:await Promise.all(['BUILDING','CAMPUS'].map(async type=>{
      const data=await get('/api/v1/resources?type='+type+'&page=0&size=100')
      return new Map(data.items.map(x=>[x.id,x]))
    }))
    const location=x=>{
      const b=buildings.get(x.parentId)
      return [campuses.get(b?.parentId)?.name,b?.name,x.name,x.code].filter(Boolean).join(' / ')
    }
    const filtered=available.filter(x=>(!f.campus||location(x).includes(f.campus))&&(!f.hint||normalize(location(x)).includes(normalize(f.hint))))
    if(!filtered.length){delete f.hint;delete f.campus;return '未匹配到教室，请重新输入校区或教室编号。'}
    if(filtered.length!==1||!f.hint)return choose('room','请选择教室（可输入教室编号缩小范围）。',filtered.map(x=>[x.id,location(x)]))
    room=filtered[0]
  }
  f.room=room.id
  const title=room.name+'（'+room.code+'）'
  if(!booking){
    if(!f.description)return '请描述故障，例如「空调不制冷」。'
    const faultType=/空调|暖气/.test(f.description)?'HVAC':/灯|照明/.test(f.description)?'LIGHTING':/插座|停电|电源/.test(f.description)?'POWER':/桌|椅|家具/.test(f.description)?'FURNITURE':'OTHER'
    return prepare('提交报修 · '+title+'\n'+f.description,orders,{roomId:room.id,faultType,description:f.description})
  }
  const instant=t=>new Date(f.day+'T'+t+':00+08:00').toISOString().replace('.000Z','Z')
  const candidates=slot=>get(seats+'/seat-candidates?'+new URLSearchParams({...slot,requiresPower:String(!!f.power),page:'0',size:'20'}))
  const weekday=new Date(f.day+'T00:00:00Z').getUTCDay()||7
  const hours=(room.openingHours??[]).filter(h=>h.day===weekday)
  const schedule=title+' · '+f.day+' 周'+'一二三四五六日'[weekday-1]+'\n'+
    (hours.length?'开放时间：'+hours.map(h=>h.start.slice(0,5)+'–'+h.end.slice(0,5)).join('、'):'当天未设置开放时段。')
  if(action==='seats'&&f.findSlots){
    if(!hours.length){
      const weekly=(room.openingHours??[]).map(h=>'周'+'一二三四五六日'[h.day-1]+' '+h.start.slice(0,5)+'–'+h.end.slice(0,5))
      return schedule+(weekly.length?'\n每周开放安排：'+weekly.join('、'):' 请联系空间管理员。')
    }
    const clock=h=>String(h).padStart(2,'0')+':00'
    const windows=[]
    for(let h=0;h<23;h++){
      const start=clock(h),end=clock(h+1)
      if(Date.parse(instant(start))<=Date.now())continue
      if(hours.some(i=>i.start.slice(0,5)<=start&&end<=i.end.slice(0,5)))windows.push({start,end})
    }
    if(!windows.length)return schedule+'\n当天没有剩余的整点一小时时段。'
    progress('正在逐时查询实际空座…')
    const entries=[]
    for(let i=0;i<windows.length&&entries.length<8;i+=3){
      const batch=windows.slice(i,i+3)
      const results=await Promise.all(batch.map(t=>candidates({roomId:room.id,startAt:instant(t.start),endAt:instant(t.end)})))
      results.forEach((r,j)=>{
        const t=batch[j]
        if(r.items.length&&entries.length<8)entries.push([t,t.start+'–'+t.end+' · '+r.total+' 个候选座位'])
      })
    }
    if(!entries.length)return schedule+'\n没有符合当前条件的整点一小时空座。'
    return choose('slot',schedule+'\n以下时段有'+(f.power?'带插座的':'')+'空座（最多展示 8 项），请选择时段。',entries)
  }
  const slot={roomId:room.id,startAt:instant(f.start),endAt:instant(f.end)}
  const when=title+'\n'+f.day+' '+f.start+'–'+f.end
  if(action==='applyRoom')return prepare('申请教室 · '+when+'\n'+f.count+' 人 · '+f.purpose,rooms,{...slot,attendees:f.count,title:f.purpose.slice(0,50),purpose:f.purpose,requestKey:crypto.randomUUID()})
  progress('正在核对座位和开放时间…')
  const result=await candidates(slot)
  if(result.reason==='OUTSIDE_OPENING_HOURS')return schedule+'\n所选时段不在开放时间内。可以问“哪个时间段可以预约？”'
  const seat=result.items.find(x=>x.id===f.seat)
  if(seat)return prepare('预约座位 · '+when+'\n座位 '+seat.code,seats+'/reservations',{...slot,seatId:seat.id})
  if(!result.items.length)return ({USER_TIME_CONFLICT:'你在此时段已有预约。',ROOM_BLOCKED:'该时段教室受占用限制。'}[result.reason]??'没有符合条件的座位。')+' 可以换个时段。'
  return choose('seat',when+'\n共 '+result.total+' 个候选，选择后还需确认。',result.items.map(x=>[x.id,x.code+(x.hasPowerOutlet?' · 有插座':'')]))
}
