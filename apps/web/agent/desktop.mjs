import {randomBytes,randomUUID} from 'node:crypto'

function json(res,data,status=200){
  if(!res.destroyed)res.writeHead(status,{'Content-Type':'application/json','Cache-Control':'no-store'}).end(JSON.stringify(data))
}

// A paired browser supplies the authenticated request on each poll. Never retain its cookie.
export function desktopBridge(){
  const links=new Map()
  function drop(link){
    links.delete(link.token)
    link.finish?.('已断开连接。')
  }
  function sweep(){
    for(const link of links.values())if(Date.now()>=link.until)drop(link)
  }
  return {
    desktop(req,res,input){
      sweep()
      const {op,token,text}=input
      if(op==='start'){
        if(links.size>=64)return json(res,{},429)
        const code=randomBytes(6).toString('hex').toUpperCase()
        const secret=randomBytes(32).toString('hex')
        links.set(secret,{code,token:secret,until:Date.now()+120000})
        return json(res,{token:secret,code})
      }
      const link=links.get(token)
      if(!link)return json(res,{},401)
      if(op==='close'){drop(link);return json(res,{message:'已断开。'})}
      if(!link.owner)return json(res,{message:'请先在网页配对，配对码 '+link.code})
      if(link.finish)return json(res,{},409)
      if(op==='approve'||op==='reject'){
        if(!link.ticket||input.key!==link.ticket.key||Date.now()>=link.ticket.until)return json(res,{},409)
        link.command={text:'',confirm:input.key,discard:op==='reject'}
      }else{
        if(op!=='ask'||typeof text!=='string'||!text.trim()||text.length>500)return json(res,{},400)
        if(text==='连接')return json(res,{message:'已配对，请输入业务需求。'})
        if(link.ticket&&Date.now()<link.ticket.until){
          return json(res,{message:'尚未提交。可发送“确认”重新打开审批，或在配对网页处理。',
            ticket:text.trim()==='确认'?link.ticket:undefined})
        }
        link.command={text}
      }
      const finish=(message,ticket)=>{
        if(link.finish!==finish)return
        clearTimeout(timer)
        if(ticket)link.ticket=ticket
        delete link.command
        delete link.finish
        json(res,{message,ticket})
      }
      const timer=setTimeout(()=>finish('网页没有及时响应。请保持配对的网页打开，核对后再试。'),30000)
      link.finish=finish
      res.once('close',()=>finish('连接已关闭'))
    },
    browser(owner,res,input){
      sweep()
      const find=()=>[...links.values()].find(l=>l.owner===owner)
      if(input.desktop==='pair'){
        const link=[...links.values()].find(l=>!l.owner&&l.code===input.text.trim().toUpperCase())
        if(!link)return json(res,{},403)
        const old=find()
        if(old)drop(old)
        Object.assign(link,{owner,until:Date.now()+900000,channel:randomUUID()})
        return json(res,{channel:link.channel})
      }
      const link=find()
      if(!link||input.channel!==link.channel)return json(res,{},401)
      if(input.desktop==='close'){drop(link);return json(res,{})}
      if(input.desktop==='confirm'||input.desktop==='discard'){
        if(!input.confirm||input.confirm!==link.ticket?.key)return json(res,{},409)
        link.finish?.('该操作已由网页接手，请查询本人记录。')
        delete link.ticket
        return {id:link.channel,input:{text:'',confirm:input.confirm,discard:input.desktop==='discard'}}
      }
      if(input.desktop!=='poll')return json(res,{},400)
      if(!link.command)return res.writeHead(204,{'Cache-Control':'no-store'}).end()
      const command=link.command
      delete link.command
      delete link.ticket
      return {id:link.channel,input:command,finish:link.finish}
    }
  }
}
