"""Network integration check. Uses a new isolated cluster, never the developer DB."""
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
from pathlib import Path
import os
import subprocess
import sys
import tempfile
import time
import urllib.parse
import urllib.request
import uuid
import local_stack as stack
from check_m1_http import BrowserHTTP, DEPT, seed

WEB = "http://127.0.0.1:5173"
M2 = "/api/v1/room-applications"
M3 = "/api/v1/maintenance"


def wait(read, expected, seconds=30):
    for _ in range(seconds*2):
        if read() == expected:
            return
        time.sleep(.5)
    raise AssertionError(f"Timeout waiting for {expected}")


def verify(keys):
    pw=keys["admin"]
    admin, _, resources = seed(WEB, pw, False)
    room = resources["room"]["id"]
    if os.environ.get("CF_BROWSER_TEST")=="1":
        subprocess.run(["node",str(stack.ROOT/"scripts/check_tabs.mjs")],env=dict(os.environ,TEST_PW=pw),check=True)

    def account(name, *roles):
        user = admin.request("/api/v1/users","POST",dict(username=name,displayName=name,
            departmentId=DEPT,roles=list(roles),password=pw),201)[1]
        client = BrowserHTTP(WEB)
        assert client.login(name,pw)["id"] == user["id"]
        return client,user["id"]

    # Two tabs share one cookie jar, but send different public selectors.
    class Tab(BrowserHTTP):
        def __init__(self, browser):
            super().__init__(WEB)
            self.opener=browser.opener
            self.tab=uuid.uuid4().hex
        def request(self,*args,**kwargs):
            kwargs.setdefault("headers",{})["X-CF-Tab"]=self.tab
            return super().request(*args,**kwargs)
    browser=BrowserHTTP(WEB)
    first,second=Tab(browser),Tab(browser)
    assert first.login("admin",pw)["username"]=="admin"
    second.request("/api/v1/auth/me",status=401)
    assert second.login("student",pw)["username"]=="student"
    assert first.request("/api/v1/auth/me")[1]["username"]=="admin"
    assert second.request("/api/m1/v1/rooms")[1]["total"]>0
    browser.request("/api/v1/auth/me",status=401)
    browser.request("/api/live",status=401)
    request=urllib.request.Request(WEB+"/api/live",headers={"X-CF-Tab":second.tab})
    with browser.opener.open(request,timeout=8) as stream:
        assert stream.readline().strip()==b": connected"
        stream.readline()
        account("syncprobe","MEMBER")
        assert stream.readline().strip()==b"data: refresh"
    first.request("/api/v1/auth/logout","POST")
    first.request("/api/v1/auth/me",status=401)
    assert second.request("/api/v1/auth/me")[1]["username"]=="student"
    print("PASS shared browser jar, two sessions, authenticated SSE and independent logout",flush=True)

    member,_ = account("combined","MEMBER","SEAT_USER","ROOM_APPLICANT","REPORTER")
    review,_ = account("reviewer","ROOM_REVIEWER")
    final,_ = account("approver","ROOM_APPROVER")
    dispatcher,_ = account("dispatcher","DISPATCHER")
    repair,worker = account("worker","REPAIRER")
    tomorrow = datetime.now(timezone(timedelta(hours=8)))+timedelta(days=1)
    start = tomorrow.replace(hour=10,minute=0,second=0,microsecond=0).astimezone(timezone.utc)
    period = dict(roomId=room,startAt=start.strftime("%Y-%m-%dT%H:00:00Z"),
                  endAt=(start+timedelta(hours=1)).strftime("%Y-%m-%dT%H:00:00Z"))
    def candidates():
        return member.request("/api/m1/v1/seat-candidates?"+urllib.parse.urlencode(period))[1]
    seat = resources["seats"][0]["id"]
    def reserve(status):
        token=member.request("/api/m1/v1/csrf")[1]["token"]
        return member.request("/api/m1/v1/reservations","POST",dict(**period,seatId=seat),status,
            headers={"Origin":WEB,"Idempotency-Key":str(uuid.uuid4()),"X-M1-CSRF-Token":token})[1]
    assert candidates()["total"] == 4
    assert member.request("/api/m1/v1/reservation-capabilities")[1]["uncheckedSources"]==[]
    app = member.request(M2,"POST",dict(**period,requestKey=str(uuid.uuid4()),title="Study",
                         purpose="Group work",attendees=2),201)[1]["application"]
    path = M2+"/"+app["id"]
    for actor in (review,final):
        app = actor.request(path+"/decisions","POST",dict(expectedVersion=app["version"],
                  step=app["currentStep"],decision="APPROVE",comment="confirmed"))[1]["application"]
    def current():
        return member.request(path)[1]["application"]
    wait(lambda:current()["status"],"APPROVED")
    assert candidates()["reason"] == "ROOM_BLOCKED"
    assert reserve(409)["code"]=="SEAT_TIME_CONFLICT"
    print("PASS shared D session and M2 approval -> M1 block",flush=True)

    def action(actor,endpoint,body,status=200):
        token=actor.request(M3+"/csrf")[1]
        return actor.request(M3+endpoint,"POST",body,status,headers={
            token["headerName"]:token["token"],"Idempotency-Key":str(uuid.uuid4())})[1]

    order=action(member,"/work-orders",dict(roomId=room,faultType="LIGHTING",description="Broken light"),201)
    manage="/management/work-orders/"+order["id"]
    fix="/repair/work-orders/"+order["id"]
    member.request(M3+manage,status=403)
    workers=dispatcher.request(M3+manage+"/candidates")[1]
    assert [row["id"] for row in workers["items"]]==[worker]
    order=action(dispatcher,manage+"/dispatch",dict(assigneeId=worker,expectedVersion=order["version"]))
    order=action(repair,fix+"/start",dict(expectedVersion=order["version"]))
    def detail():
        return dispatcher.request(M3+manage)[1]
    wait(lambda:detail().get("existingBookings"),True)
    assert current()["status"]=="APPROVED"
    member.request(path+"/cancel","POST",dict(expectedVersion=current()["version"],comment="cancel"))
    wait(lambda:current()["status"],"CANCELLED")
    assert candidates()["reason"]=="ROOM_BLOCKED"
    assert reserve(409)["code"]=="SEAT_TIME_CONFLICT"
    print("PASS scoped dispatch, conflict warning, M2 release preserves M3",flush=True)
    order=action(repair,fix+"/completion",dict(expectedVersion=order["version"],remark="Light replaced"))
    action(member,"/work-orders/"+order["id"]+"/acceptance/pass",dict(expectedVersion=order["version"]))
    wait(lambda:candidates()["total"],4)
    initial=reserve(201)["id"]
    cancel_path="/api/m1/v1/reservations/"+initial+"/cancel"
    other=BrowserHTTP(WEB)
    other.login("student",pw)
    def cancel(actor,status=200):
        token=actor.request("/api/m1/v1/csrf")[1]["token"]
        return actor.request(cancel_path,"POST",status=status,
            headers={"Origin":WEB,"X-M1-CSRF-Token":token})[1]
    member.request(cancel_path,"POST",status=403,headers={"Origin":WEB})
    assert cancel(other,404)["code"]=="RESERVATION_NOT_FOUND"
    cancelled=cancel(member)
    assert cancelled["status"]=="CANCELLED" and not cancelled["idempotent"]
    assert cancel(member)["idempotent"]
    assert member.request("/api/m1/v1/reservations?status=CANCELLED")[1]["items"][0]["id"]==initial
    assert candidates()["total"]==4
    assert reserve(201)["id"]!=initial
    print("PASS cancellation CSRF, owner isolation, replay, history and same-slot rebooking",flush=True)
    wait(lambda:any(n["source"]=="M3" for n in repair.request("/api/v1/notifications")[1]["items"]),True)
    wait(lambda:admin.request("/api/v1/audit?source=M3")[1]["total"]>=5,True)
    print("PASS real reservation write, M3 notices and D audit",flush=True)
    internal=BrowserHTTP("http://127.0.0.1:8081")
    uri="/internal/v1/room-occupancies/"+app["id"]
    def send(key,version,desired,status=200):
        return internal.request(uri,"PUT",dict(**period,operationVersion=version,
               desiredState=desired,traceId="integration"),status,headers={"Authorization":"Bearer "+keys[key]})[1]
    send("M3_OCCUPANCY_KEY",1,"ACTIVE",403)
    assert send("M2_OCCUPANCY_KEY",1,"ACTIVE")["state"]=="RELEASED"
    assert send("M2_OCCUPANCY_KEY",2,"RELEASED")["state"]=="RELEASED"
    send("M2_OCCUPANCY_KEY",2,"ACTIVE",409)
    uri="/internal/v1/room-occupancies/"+str(uuid.uuid4())
    assert send("M2_OCCUPANCY_KEY",1,"ACTIVE")["state"]=="CONFLICT"
    print("PASS credential isolation, replay, stale version and personal booking conflict",flush=True)
    # Two independent orders can restrict one room. Releasing one must leave the other intact.
    first,second=str(uuid.uuid4()),str(uuid.uuid4())
    def maintenance(order,version,state):
        return internal.request("/internal/v1/maintenance-blocks/"+order,"PUT",
             dict(roomId=room,operationVersion=version,desiredState=state),
             headers={"Authorization":"Bearer "+keys["M3_OCCUPANCY_KEY"]})[1]
    for order_id in (first,second):
        assert maintenance(order_id,3,"BLOCKED")["reasonCode"]=="EXISTING_BOOKINGS"
    maintenance(first,5,"RELEASED")
    assert candidates()["reason"]=="ROOM_BLOCKED"
    maintenance(second,5,"RELEASED")
    assert candidates()["reason"]=="USER_TIME_CONFLICT"
    # Race a fresh personal booking against the first whole-room write for the same slot.
    period.update(startAt=(start+timedelta(hours=2)).strftime("%Y-%m-%dT%H:00:00Z"),
                  endAt=(start+timedelta(hours=3)).strftime("%Y-%m-%dT%H:00:00Z"))
    uri="/internal/v1/room-occupancies/"+str(uuid.uuid4())
    def attempt_booking():
        import json, urllib.request, urllib.error
        token=member.request("/api/m1/v1/csrf")[1]["token"]
        request=urllib.request.Request(WEB+"/api/m1/v1/reservations",
            data=json.dumps(dict(**period,seatId=seat)).encode(),headers={"Origin":WEB,
            "Content-Type":"application/json","Idempotency-Key":str(uuid.uuid4()),"X-M1-CSRF-Token":token})
        try:
            with member.opener.open(request,timeout=10) as resp:
                assert resp.status==201
                return True
        except urllib.error.HTTPError as exc:
            assert exc.code==409 and json.load(exc)["code"]=="SEAT_TIME_CONFLICT"
            return False
    with ThreadPoolExecutor(2) as workers:
        individual=workers.submit(attempt_booking)
        whole=workers.submit(send,"M2_OCCUPANCY_KEY",1,"ACTIVE")
        assert (individual.result(),whole.result()["state"]) in [(True,"CONFLICT"),(False,"ACTIVE")]
    print("PASS two orders, personal preservation, concurrent booking exclusion",flush=True)
    print("PASS acceptance -> M1 availability restored",flush=True)


def main():
    with tempfile.TemporaryDirectory(prefix="cf-verify-") as home:
        stack.HOME=Path(home)
        stack.PG=stack.HOME/"pgdata"
        stack.PORT=55433
        keys=stack.config()
        stack.databases(keys)
        try:
            child=subprocess.Popen([sys.executable,"-u","-c",
                "import local_stack as s; s.PORT=55433; s.serve(s.config())"],
                env=dict(os.environ,CF_LOCAL_HOME=home),cwd=stack.ROOT/"scripts",stdout=subprocess.PIPE,text=True)
            try:
                if "initial password" not in child.stdout.readline():
                    raise RuntimeError("Isolated stack failed to start")
                verify(keys)
            finally:
                (stack.HOME/"stop").touch()
                child.wait(timeout=60)
        finally:
            stack.pgctl("-w","stop","-m","fast")


if __name__=="__main__":
    main()
