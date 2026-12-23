import test from 'node:test'
import assert from 'node:assert/strict'
import {parse,interpret} from './dialog.mjs'
import {invoke} from './plugin.mjs'

test('追问空闲时段会保留教室、日期和插座条件，并过滤已满时段',async()=>{
  const flow=parse('明天上午十点到十一点 A101',parse('帮我预约有插座的座位'))
  const room={id:'room',name:'教室',code:'A101',openingHours:[1,2,3,4,5,6,7].map(day=>({day,start:'13:30',end:'16:30'}))}
  const queries=[]
  const context={
    user:{permissions:['seats.availability.read']},flow,progress(){},
    get:async path=>{
      if(path.includes('/rooms?'))return {items:[room],total:1}
      const q=new URL(path,'http://localhost').searchParams
      assert.equal(q.get('requiresPower'),'true')
      assert.equal(q.get('roomId'),room.id)
      const hour=new Date(q.get('startAt')).getUTCHours()+8
      queries.push(hour)
      if(hour===10)return {reason:'OUTSIDE_OPENING_HOURS',items:[]}
      return hour===14?{items:[],total:0}:{items:[{id:'seat',code:'01'}],total:1}
    },
    choose:(field,label,entries)=>({field,label,entries})
  }
  assert.match(await invoke(context),/13:30–16:30/)
  context.flow=await interpret('哪个时间段可以预约呢',flow,{},()=>{})
  assert.equal(context.flow.day,flow.day)
  assert.equal(context.flow.start,undefined)
  const result=await invoke(context)
  assert.deepEqual(queries,[10,14,15])
  assert.equal(result.field,'slot')
  assert.deepEqual(result.entries.map(([slot])=>slot),[{start:'15:00',end:'16:00'}])
  context.flow=parse('15点到16点',context.flow)
  assert.equal((await invoke(context)).field,'seat')
})
