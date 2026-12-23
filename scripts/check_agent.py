"""Exercise the local assistant through Vite and four isolated services."""
import json
import os
import subprocess
import urllib.request
import uuid
import check_local_stack as suite


def verify(keys):
    pw = keys["admin"]
    admin, _, _ = suite.seed(suite.WEB, pw, False)
    admin.request("/api/v1/users", "POST", dict(username="assistanttest", displayName="test",
        departmentId=suite.DEPT, roles=["MEMBER","SEAT_USER","ROOM_APPLICANT","REPORTER"], password=pw), 201)
    tab = uuid.uuid4().hex
    headers = {"X-CF-Tab": tab, "Origin": suite.WEB, "Content-Type":"application/json"}
    class Client(suite.BrowserHTTP):
        def request(self,*args,**kwargs):
            kwargs.setdefault("headers",{})["X-CF-Tab"]=tab
            return super().request(*args,**kwargs)
    user = Client(suite.WEB)
    user.login("assistanttest",pw)

    def chat(text, expect, confirm=None, client=user, selector=tab):
        req = urllib.request.Request(suite.WEB+"/api/agent/chat",
            json.dumps(dict(text=text, confirm=confirm)).encode(), {**headers,"X-CF-Tab":selector})
        with client.opener.open(req, timeout=25) as stream:
            assert stream.headers.get_content_type()=="text/event-stream"
            events=[json.loads(line[6:]) for line in stream if line.startswith(b"data: ")]
        reply="".join(e.get("delta","") for e in events)
        assert expect in reply, (text,reply)
        print("OK",expect,flush=True)
        return events[-1].get("confirmation")

    other=Client(suite.WEB)
    other.login("admin",pw)
    chat("我的预约","没有这项权限",client=other)
    chat("预约座位","哪天")
    token=chat("明天10点到11点 A101","候选")
    assert not token
    token=chat("1","请核对")
    assert token
    chat("确认","失效",token,other)
    chat("我的预约","暂时没有")
    chat("确认","失效",token)
    chat("明天上午十点到十一点预约座位 A101","候选")
    token=chat("1","请核对")
    chat("确认","操作成功",token)
    chat("确认","失效",token)
    chat("我的预约","已预约")
    chat("取消座位","请选择")
    chat("确认","操作成功",chat("1","请核对"))
    chat("我的预约","已取消")
    token=chat("明天10点到11点申请教室 A101 2人 班会","请核对")
    chat("确认","操作成功",token)
    chat("我的申请","待审批")
    chat("撤销申请","请选择")
    chat("1","原因")
    chat("确认","操作成功",chat("原因：活动延期","请核对"))
    chat("我的申请","已撤销")
    chat("确认","操作成功",chat("报修 A101 空调坏了","请核对"))
    chat("我的工单","待派单")
    chat("取消工单","不支持")
    if os.getenv("CF_BROWSER_TEST")=="1":
        subprocess.run(["node",str(suite.stack.ROOT/"scripts/check_agent_ui.mjs")],
                       env=dict(os.environ,TEST_PW=pw),check=True)


if __name__=="__main__":
    os.environ.pop("DEEPSEEK_API_KEY",None)
    os.environ.pop("DASHSCOPE_API_KEY",None)
    suite.verify=verify
    suite.main()
