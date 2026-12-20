import {onMounted,onUnmounted,watch} from 'vue'
import {session} from './session'
import {tabFetch} from './tab'

const update='cf:refresh'
export function useLiveRefresh(read:()=>unknown){
  let timer:ReturnType<typeof setTimeout>|undefined
  function queue(){
    if(timer!==undefined)return
    timer=setTimeout(()=>{
      timer=undefined
      if(document.visibilityState!=='hidden' && session.user) void Promise.resolve(read()).catch(()=>{})
    },250)
  }
  onMounted(()=>window.addEventListener(update,queue))
  onUnmounted(()=>{clearTimeout(timer);window.removeEventListener(update,queue)})
}

export function useLiveConnection(){
  const signal=()=>window.dispatchEvent(new Event(update))
  watch(()=>session.user?.id,(user,_,cleanup)=>{
    if(!user)return
    let running=true,controller:AbortController|undefined,retry:ReturnType<typeof setTimeout>
    async function connect(){
      if(!running||document.hidden)return
      const attempt=controller=new AbortController()
      try{
        const res=await tabFetch('/api/live',{credentials:'same-origin',signal:attempt.signal})
        if(!res.ok||!res.body)return
        const reader=res.body.pipeThrough(new TextDecoderStream()).getReader()
        let pending=''
        for(;;){
          const {value,done}=await reader.read()
          if(done||attempt.signal.aborted)break
          pending+=value
          const frames=pending.split('\n\n')
          pending=frames.pop()??''
          if(frames.includes('data: refresh'))signal()
        }
      }catch{/* Reconnect after a network interruption. */}
      finally{if(running&&!attempt.signal.aborted)retry=setTimeout(connect,5000)}
    }
    function visibility(){
      clearTimeout(retry)
      controller?.abort()
      if(!document.hidden){signal();void connect()}
    }
    // Catch scheduler transitions and writes from other gateways without exposing their contents.
    const poll=setInterval(()=>{if(!document.hidden)signal()},15000)
    document.addEventListener('visibilitychange',visibility)
    cleanup(()=>{running=false;controller?.abort();clearTimeout(retry);clearInterval(poll);document.removeEventListener('visibilitychange',visibility)})
    void connect()
  },{immediate:true})
}
