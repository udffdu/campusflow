// Same API boundary in Vite and Compose. Only the three public browser cookies cross it.
import http from 'node:http'
import {pathToFileURL} from 'node:url'

const cookies=['CF_SESSION','XSRF-TOKEN','M3-XSRF-TOKEN']
const idPattern=/^[a-f0-9]{32}$/
function selectCookies(raw, suffix) {
  const selected=[]
  for(const pair of (raw||'').split(';')){
    const [name,...value]=pair.trim().split('=')
    const key=cookies.find(k=>name===k+suffix)
    if(key)selected.push(key+'='+value.join('='))
  }
  return selected.join('; ')
}
function returnedCookies(values,suffix) {
  return (values||[]).flatMap(value=>{
    const key=cookies.find(k=>value.startsWith(k+'='))
    return key?[key+suffix+value.slice(key.length)]:[]
  })
}

export function gateway(env=process.env) {
  const targets=[
    ['/api/v1/maintenance',env.M3_PROXY_TARGET||'http://127.0.0.1:8083'],
    ['/api/v1/room-applications',env.M2_PROXY_TARGET||'http://127.0.0.1:8082'],
    ['/api/m1/',env.M1_PROXY_TARGET||'http://127.0.0.1:8081'],
    ['/api/v1/',env.D_PROXY_TARGET||'http://127.0.0.1:8080']
  ]
  const listeners=new Set()
  let agent
  async function stream(res,cookie){
    const valid=async()=>{
      try{
        const check=await fetch(targets[3][1]+'/api/v1/auth/me',{headers:{cookie},redirect:'error',signal:AbortSignal.timeout(4000)})
        await check.body?.cancel()
        return check.ok
      }catch{return false}
    }
    if(!await valid()){res.writeHead(401,{'Content-Type':'application/json'}).end('{"code":"SESSION_REQUIRED"}');return}
    if(res.destroyed)return
    res.writeHead(200,{'Content-Type':'text/event-stream','Cache-Control':'no-store','X-Accel-Buffering':'no'})
    res.write(': connected\n\n')
    listeners.add(res)
    let beats=0
    const timer=setInterval(async()=>{
      if(++beats%4===0 && !await valid()){res.end();return}
      if(!res.destroyed&&!res.writableEnded)res.write(': heartbeat\n\n')
    },15000)
    res.once('close',()=>{listeners.delete(res);clearInterval(timer)})
  }
  return (req,res,next)=>{
    const path=req.url.split('?')[0]
    if(!path.startsWith('/api/'))return next()
    const tab=req.headers['x-cf-tab']
    if(tab!==undefined&&!idPattern.test(tab))return res.writeHead(400).end()
    const suffix=tab?'_'+tab:''
    const cookie=selectCookies(req.headers.cookie,suffix)
    if(['/api/agent/chat','/api/agent/desktop'].includes(path) && env.VITE_LOCAL_STACK==='true'){
      agent??=import('./agent/server.mjs').then(({assistant})=>assistant(targets,env,()=>{
        for(const client of listeners)if(!client.writableNeedDrain)client.write('data: refresh\n\n')
      }))
      return void agent.then(handle=>handle(req,res,cookie,tab)).catch(()=>{if(!res.headersSent)res.writeHead(503);res.end()})
    }
    if(path==='/api/live'&&req.method==='GET')return void stream(res,cookie)
    const route=targets.find(([prefix])=>path.startsWith(prefix))
    if(!route||path.includes('..')||!/^\/api\/[a-zA-Z0-9._/-]+$/.test(path))return res.writeHead(404).end()
    const headers={cookie}
    for(const key of ['content-type','content-length','origin','sec-fetch-site','accept','x-xsrf-token','x-m1-csrf-token','x-m3-xsrf-token','idempotency-key','x-request-id']){
      if(req.headers[key]!==undefined)headers[key]=req.headers[key]
    }
    const upstream=http.request(route[1]+req.url,{method:req.method,headers,timeout:30000},response=>{
      const out={...response.headers,'cache-control':'no-store'}
      for(const name of ['connection','keep-alive','transfer-encoding','set-cookie'])delete out[name]
      const set=returnedCookies(response.headers['set-cookie'],suffix)
      if(set.length)out['set-cookie']=set
      res.writeHead(response.statusCode,out)
      response.on('error',()=>res.destroy())
      response.pipe(res)
      if(!['GET','HEAD','OPTIONS'].includes(req.method)&&response.statusCode<300&&!/^\/api\/v1\/(auth|notifications)\//.test(path)){
        // Only signal invalidation. Clients re-read their own authorized data.
        for(const client of listeners)if(!client.writableNeedDrain)client.write('data: refresh\n\n')
      }
    })
    upstream.on('timeout',()=>upstream.destroy())
    upstream.on('error',()=>{if(!res.headersSent)res.writeHead(502).end();else res.destroy()})
    res.on('close',()=>{if(!res.writableFinished)upstream.destroy()})
    req.pipe(upstream)
  }
}
if(process.argv[1]&&import.meta.url===pathToFileURL(process.argv[1]).href){
  const handle=gateway()
  http.createServer((req,res)=>handle(req,res,()=>res.writeHead(404).end())).listen(8090,'0.0.0.0')
}
