<script setup lang="ts">
import {onUnmounted,ref} from 'vue'
import {tabFetch} from '../tab'
const code=ref(''),channel=ref(''),note=ref(''),confirmation=ref(''),busy=ref(false)
const controller=new AbortController()
let timer:ReturnType<typeof setTimeout>
function request(desktop:string,text='',confirm?:string){
  return tabFetch('/api/agent/chat',{method:'POST',headers:{'Content-Type':'application/json'},
    body:JSON.stringify({desktop,channel:channel.value,text,confirm}),signal:controller.signal})
}
async function connect(){
  if(busy.value||!code.value.trim())return
  busy.value=true
  try{
    const r=await request('pair',code.value)
    if(!r.ok)throw Error()
    channel.value=(await r.json()).channel
    code.value=''
    note.value='已连接。请在 DSH 原对话中输入需求。'
    timer=setTimeout(poll,200)
  }catch{note.value='配对失败，请检查登录和两分钟内生成的配对码。'}
  finally{busy.value=false}
}
async function poll(){
  if(!channel.value||controller.signal.aborted)return
  try{
    const r=await request('poll')
    if(!r.ok)throw Error()
    if(r.status!==204)await receive(r)
    if(!controller.signal.aborted&&channel.value)timer=setTimeout(poll,1200)
  }catch{channel.value='';note.value='连接已结束。请在 DSH 重新连接。'}
}
async function receive(r:Response){
  if(!r.ok)throw Error()
  const events=(await r.text()).split('\n').filter(l=>l.startsWith('data: ')).map(l=>JSON.parse(l.slice(6)))
  note.value=events.map(e=>e.delta||'').join('')
  confirmation.value=events.at(-1)?.confirmation||''
}
async function decide(accept:boolean){
  if(busy.value||!confirmation.value)return
  busy.value=true
  try{
    const r=await request(accept?'confirm':'discard','',confirmation.value)
    if(r.status!==409)await receive(r)
  }catch{note.value='连接异常，请先查询本人记录。';confirmation.value='';channel.value=''}
  finally{busy.value=false}
}
function disconnect(){
  clearTimeout(timer)
  if(channel.value)void tabFetch('/api/agent/chat',{method:'POST',keepalive:true,headers:{'Content-Type':'application/json'},
    body:JSON.stringify({desktop:'close',channel:channel.value,text:''})}).catch(()=>{})
  controller.abort()
}
onUnmounted(disconnect)
</script>

<template>
  <div class="bridge">
    <strong>DSH 桌面端 · {{channel?'已配对':'连接授权'}}</strong>
    <template v-if="!channel">
      <p>在本机 DSH 输入「调用 campusflow 工具，连接」。仅输入自己会话生成的配对码。</p>
      <p>查询结果会返回该 DSH 对话及其模型。授权后可在 DSH 直接确认预约、撤销和报修，也可在这里确认。</p>
      <form @submit.prevent="connect">
        <input aria-label="DSH 配对码" placeholder="12 位配对码" v-model.trim="code" maxlength="12" autocomplete="off">
        <button :disabled="busy||code.length!==12">授权连接</button>
      </form>
    </template>
    <small v-else>有效期 15 分钟。保持本页打开，点“断开 DSH”结束授权。</small>
    <p role="status">{{note}}</p>
    <template v-if="confirmation">
      <button :disabled="busy" @click="decide(true)">确认执行</button>
      <button :disabled="busy" @click="decide(false)">放弃</button>
    </template>
    <small v-if="channel">确认或放弃后，可在 DSH 查询本人记录。</small>
  </div>
</template>

<style scoped>
.bridge{flex:1;overflow:auto;padding:22px;background:#f6f8f4;line-height:1.65}
p{white-space:pre-wrap;overflow-wrap:anywhere}
form{display:flex;gap:8px}
input{min-width:0;flex:1}
button{background:#195945;color:white;padding:9px 12px;border:0;border-radius:10px;cursor:pointer;margin-right:6px}
button:disabled{opacity:.5}
small{display:block;color:#516e62;margin-top:12px}
</style>
