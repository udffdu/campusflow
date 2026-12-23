"""Persistent single-machine CampusFlow developer stack. No test fixtures."""
import argparse
import hashlib
import sys
from datetime import datetime, timezone
import base64
import json
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import tempfile
import time

ROOT = Path(__file__).resolve().parents[1]
HOME = Path(os.environ.get("CF_LOCAL_HOME", Path(os.environ.get("LOCALAPPDATA", Path.home())) / "CampusFlow-local"))
PG = HOME / "pgdata"
PORT = 55432
MODULES = ("platform", "seats", "rooms", "maintenance")
HOST = "127.0.0.1"


def binary(name):
    folder = os.getenv("PG_BIN")
    tool = shutil.which(name, path=folder)
    if not tool:
        raise SystemExit("Set PG_BIN to the PostgreSQL bin directory")
    return tool


def config():
    HOME.mkdir(parents=True, exist_ok=True, mode=0o700)
    path = HOME / "credentials.json"
    if not path.exists():
        if PG.exists():
            raise SystemExit("Missing original credentials. Restore from backup.")
        values = {key: secrets.token_urlsafe(32) for key in
                  (*MODULES, "owner", "admin", "M1_SERVICE_KEY", "M2_SERVICE_KEY", "M3_SERVICE_KEY",
                   "M2_OCCUPANCY_KEY", "M3_OCCUPANCY_KEY")}
        for key in ("M1_CSRF_SECRET", "M1_CHECKIN_SECRET"):
            values[key] = base64.b64encode(secrets.token_bytes(32)).decode()
        with os.fdopen(os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), "w") as f:
            json.dump(values, f, indent=2)
    return json.loads(path.read_text())


def pgctl(*args, check=True):
    return subprocess.run([binary("pg_ctl"), "-D", str(PG), *args], check=check).returncode


def databases(keys):
    if not (PG / "PG_VERSION").exists():
        with tempfile.TemporaryDirectory(dir=HOME) as work:
            pw = Path(work)/"init"
            pw.write_text(keys["owner"]+"\n", encoding="ascii")
            subprocess.run([binary("initdb"), "-D", str(PG), "-U", "cf_owner", "-E", "UTF8",
                            "--locale=C", "--auth=scram-sha-256", "--pwfile="+str(pw)],check=True)
    if pgctl("status", check=False):
        pgctl("-o", f"-p {PORT} -h {HOST}", "-l", str(HOME / "postgres.log"), "-w", "start")
    env = dict(os.environ, PGPASSWORD=keys["owner"], PGCLIENTENCODING="UTF8")

    def sql(query):
        return subprocess.check_output([binary("psql"), "-X", "-w", "-qAt", "-v", "ON_ERROR_STOP=1",
            "-h", HOST, "-p", str(PORT), "-U", "cf_owner", "-d", "postgres"],
            input=query+"\n", env=env, text=True, encoding="utf-8").strip()

    if Path(sql("show data_directory;")).resolve() != PG.resolve():
        raise SystemExit("Refusing to provision a different database cluster")
    for module in MODULES:
        name = "cf_" + module
        if not sql(f"select 1 from pg_roles where rolname='{name}';"):
            password = keys[module].replace("'", "''")
            sql(f"CREATE ROLE {name} LOGIN PASSWORD '{password}';")
        if not sql(f"select 1 from pg_database where datname='{name}';"):
            sql(f"CREATE DATABASE {name} OWNER {name};")
        sql(f"REVOKE ALL ON DATABASE {name} FROM PUBLIC;")
    print("PostgreSQL ready:", PG, PORT, flush=True)


def build():
    for module in MODULES:
        mvn = os.getenv("CF_MAVEN_EXECUTABLE") or str(ROOT/"services/platform"/("mvnw.cmd" if os.name=="nt" else "mvnw"))
        args = [mvn, "-B", "-f", str(ROOT/f"services/{module}/pom.xml"), "-DskipTests", "package"]
        if os.getenv("CF_MAVEN_OFFLINE")=="1":
            args.append("-o")
        subprocess.run(args, check=True)
    if not all((ROOT/"apps/web/node_modules"/path).exists() for path in ("vite/bin/vite.js","@deepseek-ai/dsh-tools/package.json")):
        subprocess.run(["npm.cmd" if os.name=="nt" else "npm","ci"],cwd=ROOT/"apps/web",check=True)


def service_env(module, keys):
    d = "http://127.0.0.1:8080"
    prefix = dict(platform="", seats="M1_", rooms="ROOMS_", maintenance="M3_")[module]
    values = {
        "platform": dict(BOOTSTRAP_ADMIN_PASSWORD=keys["admin"]),
        "seats": dict(M1_D_BASE_URL=d, M1_INTEGRATION="true", M1_WRITE_ENABLED="true", M1_BROWSER_ORIGIN="http://127.0.0.1:5173",
                      M1_MAX_ADVANCE="PT24H", M1_MAX_DURATION="PT4H", M1_ADVANCE_MODE="CALENDAR_DAYS",
                      M1_LIFECYCLE_ENABLED="true", M1_REMINDERS_ENABLED="true"),
        "rooms": dict(PLATFORM_URL=d, M1_URL="http://127.0.0.1:8081"),
        "maintenance": dict(M3_D_URL=d, M3_COOKIE_SECURE="false", M3_LIFECYCLE_ENABLED="true", M3_AUDIT_ENABLED="true",
                            M3_INTEGRATION="true", M1_URL="http://127.0.0.1:8081")
    }[module]
    for key in dict(platform="M1_SERVICE_KEY M2_SERVICE_KEY M3_SERVICE_KEY",
                    seats="M1_SERVICE_KEY M1_CSRF_SECRET M1_CHECKIN_SECRET M2_OCCUPANCY_KEY M3_OCCUPANCY_KEY",
                    rooms="M2_SERVICE_KEY M2_OCCUPANCY_KEY", maintenance="M3_SERVICE_KEY M3_OCCUPANCY_KEY")[module].split():
        values[key] = keys[key]
    values[prefix+"DATABASE_URL"] = f"jdbc:postgresql://{HOST}:{PORT}/cf_{module}"
    values[prefix+"DATABASE_USER"] = "cf_"+module
    values[prefix+"DATABASE_PASSWORD"] = keys[module]
    return dict(values, COOKIE_SECURE="false", SERVER_ADDRESS=HOST)


def backup():
    """Publish only complete, checked snapshots. Never initialize a missing database here."""
    if not (PG/"PG_VERSION").is_file() or not (HOME/"credentials.json").is_file():
        raise SystemExit("Start the existing development cluster before backing up")
    keys=config()
    connection=["-w","-h",HOST,"-p",str(PORT)]
    location=subprocess.check_output([binary("psql"),*connection,"-XAt","-U","cf_owner","-d","postgres",
                                      "-c","show data_directory"],env=dict(os.environ,PGPASSWORD=keys["owner"],
                                      PGCLIENTENCODING="UTF8"),encoding="utf8").strip()
    if Path(location).resolve()!=PG.resolve():
        raise SystemExit("Wrong database cluster")
    directory=HOME/"backups"
    directory.mkdir(mode=0o700,exist_ok=True)
    stamp=datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    with tempfile.TemporaryDirectory(dir=directory) as work:
        part=Path(work)/"snapshot"
        part.mkdir(mode=0o700)
        checks=[]
        for module in MODULES:
            name="cf_"+module
            archive=part/(name+".dump")
            subprocess.run([binary("pg_dump"),*connection,"-U",name,"-Fc","-f",str(archive),name],
                           env=dict(os.environ,PGPASSWORD=keys[module]),check=True)
            subprocess.run([binary("pg_restore"),"-l",str(archive)],stdout=subprocess.DEVNULL,check=True)
            with archive.open("rb") as stream:
                checks.append(hashlib.file_digest(stream,"sha256").hexdigest()+"  ./"+archive.name)
        (part/"SHA256SUMS").write_text("\n".join(checks)+"\n",encoding="ascii",newline="\n")
        part.rename(directory/stamp)
    print("Snapshot ready",directory/stamp,flush=True)


def web_command(agent_file=None):
    cmd = ["node"]
    if agent_file is not None and agent_file.is_file():
        cmd.append(f"--env-file={agent_file}")
    return [*cmd, "node_modules/vite/bin/vite.js", "--host", HOST, "--strictPort"]


def serve(keys,auto_backup=False,agent_file=None):
    procs = {}
    clean = {k:v for k,v in os.environ.items() if k not in ("DEEPSEEK_API_KEY","DASHSCOPE_API_KEY") and not k.startswith(
        ("SPRING_", "M1_", "M2_", "M3_", "ROOMS_", "PLATFORM_", "VITE_", "DATABASE_", "BOOTSTRAP_", "PGPASSWORD",
         "JAVA_TOOL_OPTIONS", "D_PROXY_TARGET", "PORT", "SERVER_"))}
    next_backup=0
    job=None
    stop = HOME/"stop"
    for port in (8080,8081,8082,8083,5173):
        with socket.socket() as sock:
            sock.bind((HOST,port))
    stop.unlink(missing_ok=True)
    try:
        for index,module in enumerate(MODULES):
            jar = ROOT/f"services/{module}/target/{module}-0.1.0-SNAPSHOT.jar"
            with (HOME/f"{module}.log").open("w") as log:
                procs[8080+index] = subprocess.Popen(["java","-jar",str(jar)],cwd=ROOT,
                    env={**clean,**service_env(module,keys)},stdout=log,stderr=subprocess.STDOUT)
        with (HOME/"web.log").open("w") as log:
            # Only normal local startup opts in. Isolated tests never load developer model credentials.
            web_env = dict(clean, VITE_M3_INTEGRATION_APPROVED="true", VITE_LOCAL_STACK="true")
            if agent_file is not None:
                for key in ("DEEPSEEK_API_KEY", "DASHSCOPE_API_KEY"):
                    if os.getenv(key):
                        web_env[key] = os.environ[key]
            procs[5173] = subprocess.Popen(web_command(agent_file), cwd=ROOT/"apps/web",
                                           env=web_env, stdout=log, stderr=subprocess.STDOUT)
        pending = set(procs)
        deadline = time.monotonic()+120
        while not stop.exists():
            for port,proc in procs.items():
                if proc.poll() is not None:
                    raise SystemExit(f"Service {port} exited. See {HOME}")
            if pending:
                for port in pending.copy():
                    with socket.socket() as sock:
                        sock.settimeout(.2)
                        if sock.connect_ex((HOST,port))==0:
                            pending.remove(port)
                if not pending:
                    print(f"http://{HOST}:5173 | admin | initial password: admin field in {HOME/'credentials.json'}",flush=True)
                elif time.monotonic()>deadline:
                    raise SystemExit(f"Startup timeout {pending}. See {HOME}")
            if auto_backup and not pending:
                if job is not None and job.poll() is not None:
                    delay=86400 if job.returncode==0 else 300
                    next_backup=time.time()+delay
                    job=None
                if job is None and time.time()>=next_backup:
                    latest=max((x.stat().st_mtime for x in (HOME/"backups").glob("20*/SHA256SUMS")),default=0)
                    next_backup=latest+86400
                    if time.time()>=next_backup:
                        with (HOME/"backup.log").open("a") as log:
                            job=subprocess.Popen([sys.executable,__file__,"backup"],stdout=log,stderr=log)
            time.sleep(1)
    except KeyboardInterrupt:
        pass
    finally:
        if job is not None:
            job.wait()
        for p in reversed(list(procs.values())):
            if p.poll() is None:
                p.terminate()
            p.wait(timeout=15)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("command", choices=["build","init","start","stop","stop-db","backup"],default="start",nargs="?")
    parser.add_argument("--no-build",action="store_true")
    args = parser.parse_args()
    if args.command=="backup":
        backup()
    elif args.command=="stop":
        (HOME/"stop").touch()
    elif args.command=="stop-db":
        pgctl("-w","stop","-m","smart")
    else:
        if args.command=="build" or (args.command=="start" and not args.no_build):
            build()
        if args.command!="build":
            keys=config()
            databases(keys)
            if args.command=="start":
                serve(keys,auto_backup=True,agent_file=ROOT/".env.agent.local")
