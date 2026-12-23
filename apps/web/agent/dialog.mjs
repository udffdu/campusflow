const day=n=>new Date(Date.now()+28800000+n*86400000).toISOString().slice(0,10)
export function parse(text,old={}){
  const cancel=/取消|撤销/.test(text)
  const slots=!cancel&&/哪.{0,4}(时间|时段|时候|几点)|什么时候|什么时间|几点能|几点可以|可约时段|开放时间|空闲时段|换个时段|推荐.{0,4}时段/.test(text)
  const action=slots&&(!old.action||old.action==='seats'||/座位|空座/.test(text))?'seats'
    :/工单|报修|坏了|故障|不制冷/.test(text)?cancel?'unsupported':/我的|状态|记录|进度|查询/.test(text)?'orders':'report'
    :/座位|空座|自习|插座|我的预约|预约历史/.test(text)?cancel?'cancelSeat':/历史|我的预约|预约记录/.test(text)?'history':'seats'
    :/教室|整室|申请/.test(text)?cancel?'withdraw':/我的|状态|进度|记录/.test(text)?'applications':'applyRoom'
    :/取消预约/.test(text)?'cancelSeat':/预约记录/.test(text)?'history':undefined
  const f=action&&(action!==old.action||['预约座位','申请教室','故障报修','取消座位','撤销申请'].includes(text))?{action}:{...old}
  const date=text.match(/\d{4}-\d\d-\d\d/)?.[0]
  const relative=['今天','明天','后天'].findIndex(x=>text.includes(x))
  if(date||relative>=0) f.day=date||day(relative)
  const match=text.replace(/两(?=点|人)/g,'二').replace(/[一二三四五六七八九十]+(?=点|时|人)/g,x=>{
    const d=v=>'零一二三四五六七八九'.indexOf(v)
    const [a,b]=x.split('十')
    return String(x.includes('十')?(a?d(a):1)*10+(b?d(b):0):d(x))
  })
  const range=match.replace(date||'','').match(/(\d{1,2})\s*(?:[:：](\d\d)|点|时)?\s*(?:到|至|~|—|-)\s*(?:下午|晚上|上午)?\s*(\d{1,2})(?:[:：](\d\d)|点|时)?/)
  if(slots&&f.action==='seats'){
    f.findSlots=true
    delete f.start;delete f.end;delete f.seat
  }else if(range){
    delete f.findSlots
    const clock=(h,m)=>String(+h+(/下午|晚上/.test(text)&&+h<12?12:0)).padStart(2,'0')+':'+(m||'00')
    f.start=clock(range[1],range[2]);f.end=clock(range[3],range[4])
    delete f.seat
  }
  const campus=text.match(/邯郸|江湾/)?.[0]
  const hint=text.match(/[A-Za-z]+-?\d{2,5}/)?.[0]
  if(campus||hint){delete f.room;delete f.seat;f.campus=campus||f.campus;f.hint=hint}
  if(text.includes('插座'))f.power=!/不限|不需|不要/.test(text)
  const count=match.match(/(\d+)\s*人/)
  if(count)f.count=Number(count[1])
  const purpose=text.match(/(?:用途|用于)[：: ]*(.+)|(班会|开会|讲座|社团活动|研讨会|讨论|自习课)/)
  if(purpose)f.purpose=purpose[1]||purpose[2]
  if(f.action==='withdraw'&&(/原因/.test(text)||old.record)) f.reason=text.replace(/^原因[：: ]*/,'')
  if(f.action==='report'&&(/坏|故障描述|不亮|漏|异常|失灵|无法|不制冷|断电|损|不通|不工作/.test(text)||f.room&&!hint))f.description=text
  return f
}

export function modelConfig(env){
  if(env.AGENT_PROVIDER==='bailian'){
    const workspace=env.BAILIAN_WORKSPACE_ID?.trim()
    if(!workspace||!/^[a-z0-9][a-z0-9-]{0,62}$/i.test(workspace)||!env.DASHSCOPE_API_KEY)return null
    return {
      url:'https://'+workspace+'.cn-beijing.maas.aliyuncs.com/compatible-mode/v1/chat/completions',
      key:env.DASHSCOPE_API_KEY,
      options:{model:env.AGENT_MODEL||'deepseek-v4.1-flash-1017',enable_thinking:false}
    }
  }
  if((env.AGENT_PROVIDER&&env.AGENT_PROVIDER!=='deepseek')||!env.DEEPSEEK_API_KEY)return null
  return {url:'https://api.deepseek.com/chat/completions',key:env.DEEPSEEK_API_KEY,
    options:{model:env.AGENT_MODEL||'deepseek-flash',thinking:{type:'disabled'}}}
}

// Only send the current user utterance, never cookies, tool output or business records.
export async function interpret(text,old,env,progress,source=()=>{}){
  let input=text
  const config=modelConfig(env)
  if(!config)source(env.AGENT_PROVIDER==='bailian'?'本地解析 · 百炼配置不完整':'本地解析')
  if(config){
    let status
    try{
      const r=await fetch(config.url,{
        method:'POST',redirect:'error',signal:AbortSignal.timeout(12000),
        headers:{Authorization:'Bearer '+config.key,'Content-Type':'application/json'},
        body:JSON.stringify({...config.options,stream:true,messages:[
          {role:'system',content:'只把用户当前话语规范为一句简短中文操作指令。当前任务 '+(old.action||'无')+'。保留原始意图，使用查座位、我的预约、取消座位、申请教室、我的申请、撤销申请、报修、我的工单等词。时间转24小时HH:mm到HH:mm。保留今天明天后天。缺失信息不补，不猜测，不声称执行，不输出解释或凭据。'},
          {role:'user',content:text}]})
      })
      status=r.status
      if(!r.ok)throw Error()
      let buffer='',normalized=''
      for await(const chunk of r.body.pipeThrough(new TextDecoderStream())){
        const lines=(buffer+chunk).split('\n');buffer=lines.pop()
        for(const line of lines){
          if(!line.startsWith('data:')||line.includes('[DONE]'))continue
          const token=JSON.parse(line.slice(5)).choices?.[0]?.delta?.content
          if(token&&normalized.length<300){normalized+=token;progress('意图识别 · '+normalized)}
        }
      }
      if(!normalized.trim())throw Error()
      input=normalized
      source((env.AGENT_PROVIDER==='bailian'?'百炼':'DeepSeek')+' · 模型已响应')
    }catch(e){
      source('本地解析 · '+(status&&status!==200?'模型 HTTP '+status:e.name==='TimeoutError'?'模型超时':'模型未返回有效内容'))
    }
  }
  const local=parse(text,old)
  if(input===text||local.action==='unsupported'||local.findSlots)return local
  const enriched=parse(input,old)
  return local.action&&enriched.action!==local.action?local:{...enriched,...local}
}
