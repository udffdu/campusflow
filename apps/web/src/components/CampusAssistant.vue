<script setup lang="ts">
import {computed,nextTick,onUnmounted,ref} from 'vue'
import {can} from '../session'
import {tabFetch} from '../tab'
import {maintenanceEnabled} from '../maintenance'
import DesktopLink from './DesktopLink.vue'
const desktop=ref(false)

const open=ref(false),busy=ref(false),input=ref(''),status=ref('')
const log=ref<HTMLElement>()
const messages=ref<{mine:boolean;text:string;source?:string}[]>([])
const options=ref<{text:string;value:string}[]>([])
const confirmation=ref('')
const shortcuts=computed(()=>[
  ['预约座位','seats.availability.read'],['我的预约','seats.reservations.read.own'],
  ['取消座位','seats.reservations.create'],['申请教室','rooms.apply'],
  ['我的申请','rooms.read'],['撤销申请','rooms.apply'],
  ['故障报修','maintenance.report'],['我的工单','maintenance.read.own']
].filter(([,permission])=>can(permission)&&(!permission.startsWith('maintenance')||maintenanceEnabled())))
const controller=new AbortController()
onUnmounted(()=>controller.abort())
function bottom(){void nextTick(()=>log.value?.scrollTo?.(0,log.value.scrollHeight))}
async function ask(text:string,confirm?:string,label=text){
  if(busy.value||!text.trim())return
  busy.value=true
  input.value=''
  options.value=[]
  confirmation.value=''
  if(text==='重置')messages.value=[]
  messages.value.push({mine:true,text:label},{mine:false,text:''})
  const reply=messages.value[messages.value.length-1]
  status.value='正在连接…'
  bottom()
  try{
    const response=await tabFetch('/api/agent/chat',{method:'POST',headers:{'Content-Type':'application/json'},
      body:JSON.stringify({text,confirm}),signal:controller.signal})
    if(!response.ok||!response.body)throw Error()
    const reader=response.body.pipeThrough(new TextDecoderStream()).getReader()
    let buffered=''
    while(true){
      const {done,value}=await reader.read()
      if(done)break
      const events=(buffered+value).split('\n\n')
      buffered=events.pop()||''
      for(const row of events){
        const event=JSON.parse(row.slice(6))
        if(event.status)status.value=event.status
        if(event.source)reply.source=event.source
        if(event.delta){reply.text+=event.delta;status.value=''}
        if(event.options)options.value=event.options
        if(event.confirmation)confirmation.value=event.confirmation
        bottom()
      }
    }
    if(!reply.text)throw Error()
  }catch{reply.text+='连接中断，请检查登录和本地服务。提交后请先查看本人记录。'}
  finally{busy.value=false;status.value='';bottom()}
}
</script>
<template>
  <aside class="assistant">
    <button v-if="!open" class="launcher" @click="open=true;bottom()">✦　智能助手</button>
    <section v-show="open" aria-label="校园智能助手">
      <header><strong>✦ CampusFlow</strong><button @click="desktop=!desktop">{{desktop?'断开 DSH':'连接 DSH'}}</button><button v-if="!desktop" :disabled="busy" @click="ask('重置')">新对话</button><button aria-label="收起" @click="open=false">✕</button></header>
      <DesktopLink v-if="desktop"/>
      <template v-else>
      <div ref="log" class="thread" role="log">
        <p>你好，今天想办什么？<br>试试「明天上午 9 点到 11 点预约座位」。</p>
        <small>仅输入业务需求，勿发送密码或签到码。</small>
        <p v-for="(m,i) in messages" :key="i" :class="{mine:m.mine}" v-show="m.text">{{m.text}}<small v-if="m.source" class="source">{{m.source}}</small></p>
        <small v-if="status">{{status}}</small>
        <div class="choices" v-if="options.length">
          <button v-for="o in options" :key="o.value" :disabled="busy" @click="ask(o.value,undefined,o.text)">{{o.value}} · {{o.text}}</button>
        </div>
        <div v-if="confirmation" class="choices">
          <button class="accept" :disabled="busy" @click="ask('确认',confirmation)">确认执行</button>
          <button :disabled="busy" @click="ask('放弃')">放弃</button>
        </div>
      </div>
      <div class="shortcuts"><button v-for="[title] in shortcuts" :key="title" :disabled="busy" @click="ask(title)">{{title}}</button></div>
      <form @submit.prevent="ask(input)"><input v-model="input" maxlength="500" aria-label="输入需求" placeholder="说说你的需求…" /><button class="accept" :disabled="busy||!input.trim()">发送</button></form>
      </template>
    </section>
  </aside>
</template>
<style scoped>
.assistant{position:fixed;bottom:20px;right:20px;z-index:60;font-size:14px;color:#183e35}
section,.launcher{box-shadow:0 12px 48px #092c2530}
section{width:min(410px,calc(100vw - 32px));height:min(625px,calc(100dvh - 44px));display:flex;flex-direction:column;border-radius:20px;overflow:hidden;background:white;border:1px solid #dde6de}
button{border:1px solid #ceded5;background:white;color:#185945;font:inherit;border-radius:14px;padding:8px 12px;cursor:pointer}
button:disabled{opacity:.55;cursor:default}
button:hover:enabled{filter:brightness(.94)}
.launcher,.accept,header{background:#195945;color:white}
.launcher{padding:14px 21px;border-radius:30px;font-weight:bold}
header,form,.choices,.shortcuts{display:flex;align-items:center;gap:7px;flex-wrap:wrap;padding:12px}
header strong{margin-right:auto;font-size:16px}
header button{border:0;color:white;background:#ffffff16}
.thread{flex:1;overflow:auto;padding:16px;background:#f6f8f4;overscroll-behavior:contain}
p{white-space:pre-wrap;overflow-wrap:anywhere;line-height:1.7;padding:11px 14px;border-radius:14px 14px 14px 3px;background:white;width:fit-content;max-width:94%;margin:10px 0}
.mine{margin-left:auto;background:#dfeedd;border-radius:14px 14px 3px 14px}
.choices{padding:0}
.choices button{text-align:left;overflow-wrap:anywhere}
.shortcuts{padding-bottom:0;font-size:13px}
.shortcuts button{padding:5px 8px}
input{min-width:0;flex:1}
small{color:#516e62}
.source{display:block;margin-top:6px;font-size:12px}
</style>
