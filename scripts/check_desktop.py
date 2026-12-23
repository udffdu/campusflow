"""Isolated DSH desktop smoke test. Run after a local build, with Chrome and playwright-core."""
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import time
from contextlib import ExitStack
import local_stack as stack
from check_m1_http import seed

WEB = "http://127.0.0.1:15173"


def main():
    for port in (15173,18080,18081,18082,18083,55434):
        with socket.socket() as sock:
            sock.bind((stack.HOST,port))
    with tempfile.TemporaryDirectory(prefix="cf-desktop-") as folder, ExitStack() as cleanup:
        stack.HOME=Path(folder)
        stack.PG=stack.HOME/"pgdata"
        stack.PORT=55434
        keys=stack.config()
        stack.databases(keys)
        cleanup.callback(stack.pgctl,"-w","stop","-m","fast")
        clean={k:v for k,v in os.environ.items() if not k.startswith(
            ("DASHSCOPE_","DEEPSEEK_","AGENT_","VITE_","M1_","M2_","M3_","SPRING_","PLATFORM_","DATABASE_","SERVER_","ROOMS_"))}

        def launch(cmd, env, cwd):
            proc=subprocess.Popen(cmd,env={**clean,**env},cwd=cwd,stdout=subprocess.DEVNULL)
            def stop():
                if proc.poll() is None:
                    proc.terminate()
                proc.wait(timeout=15)
            cleanup.callback(stop)
            return proc

        processes=[]
        for i,module in enumerate(stack.MODULES):
            env=stack.service_env(module,keys)
            for k in ("M1_D_BASE_URL","PLATFORM_URL","M3_D_URL","M1_URL"):
                if k in env:
                    env[k]=env[k].replace(":808",":1808")
            env[("PORT","M1_PORT","ROOMS_PORT","M3_PORT")[i]]=str(18080+i)
            jar=stack.ROOT/f"services/{module}/target/{module}-0.1.0-SNAPSHOT.jar"
            processes.append(launch(["java","-jar",str(jar)],env,stack.ROOT))
        web=stack.ROOT/"apps/web"
        # Use a separate Vite instance and keep the application's loopback origin checks intact.
        server="""
        import {createServer} from 'vite'
        import vue from '@vitejs/plugin-vue'
        import {gateway} from './gateway.mjs'
        const handler=gateway(process.env)
        const server=await createServer({configFile:false,plugins:[vue(),{
          name:'isolated-desktop-test',configureServer(v){
            v.middlewares.use((req,res,next)=>{
              if(req.url.startsWith('/api/')){
                req.headers.host='127.0.0.1:5173'
                if(req.headers.origin==='http://127.0.0.1:15173')req.headers.origin='http://127.0.0.1:5173'
              }
              handler(req,res,next)
            })
          }
        }],server:{host:'127.0.0.1',port:15173,strictPort:true},cacheDir:process.env.TEST_CACHE})
        await server.listen()
        """
        env={key+"_PROXY_TARGET":"http://127.0.0.1:"+str(18080+i) for i,key in enumerate(("D","M1","M2","M3"))}
        processes.append(launch(["node","--input-type=module","-e",server],
            dict(env,VITE_LOCAL_STACK="true",VITE_M3_INTEGRATION_APPROVED="true",TEST_CACHE=folder+"/vite"),web))
        for port in (15173,18080,18081,18082,18083):
            for _ in range(120):
                assert all(p.poll() is None for p in processes),"service exited"
                with socket.socket() as sock:
                    sock.settimeout(.2)
                    if not sock.connect_ex((stack.HOST,port)):
                        break
                time.sleep(.3)
            else:
                raise RuntimeError(f"Startup timeout {port}")
        admin,_,_=seed(WEB,keys['admin'],False)
        from check_m1_http import DEPT
        admin.request("/api/v1/users","POST",dict(username="desktoptest",displayName="test",
            departmentId=DEPT,roles=["MEMBER","SEAT_USER","ROOM_APPLICANT","REPORTER"],password=keys["admin"]),201)
        subprocess.run(["node",str(stack.ROOT/"scripts/check_desktop.mjs")],
                       env=dict(clean,TEST_PW=keys["admin"]),check=True,timeout=130)


if __name__=="__main__":
    main()
