"""Rotate only the demo workspace. Prior SQL, Redis and MQ evidence is retained."""
import fcntl
import os
from pathlib import Path
import re
import secrets
import shlex
import signal
import socket
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
STATE = ROOT / ".local/web-demo"
ACTIVE = STATE / "active-round"
COMPOSE = str(ROOT / "infra/web-demo/compose.yaml")
LABEL = "com.jiyao.demo-checkout"


def docker(*args, data=None):
    return subprocess.check_output(["docker", *args], input=data, text=True).strip()


def round_id():
    if not ACTIVE.exists():
        return ""
    value = ACTIVE.read_text().strip()
    if not re.fullmatch(r"[0-9a-f]{12}", value):
        raise SystemExit("演示轮次文件无效，无法选择数据源。")
    return value


def redis_name(r):
    return "invite-web-round-" + r if r else "jiyao-demo-redis-1"


def validate_stack():
    endpoint = os.environ.get("DOCKER_HOST") or docker(
        "context", "inspect", "--format", "{{.Endpoints.docker.Host}}", docker("context","show"))
    if not endpoint.startswith("unix://"):
        raise SystemExit("此演示命令仅支持本机 Docker socket。")
    for service in ("mysql", "broker", "redis"):
        labels = docker("inspect", "-f",
                        '{{index .Config.Labels "com.docker.compose.project"}}|'
                        '{{index .Config.Labels "com.docker.compose.project.config_files"}}|'
                        '{{index .Config.Labels "com.docker.compose.service"}}',
                        f"jiyao-demo-{service}-1")
        if labels != f"jiyao-demo|{COMPOSE}|{service}":
            raise SystemExit("容器不属于本项目演示栈，取消操作。")


def check_round_redis(r):
    name = redis_name(r)
    if r and docker("inspect", "-f", '{{index .Config.Labels "'+LABEL+'"}}', name) != COMPOSE:
        raise SystemExit("Redis 容器归属不匹配。")
    return name


def db(sql):
    docker("exec","-i","jiyao-demo-mysql-1","sh","-c",
           'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot --default-character-set=utf8mb4',
           data=sql)


def topic(r):
    return "InviteWebDemo" + r


def reset(old):
    with socket.socket() as sock:
        if sock.connect_ex(("127.0.0.1", 8082)) == 0:
            raise SystemExit("请先停止监听 8082 的演示后端，再执行 reset。")
    if old:
        check_round_redis(old)
    r = secrets.token_hex(6)
    schema = "invite_web_round_" + r
    db(f"CREATE DATABASE {schema} CHARACTER SET utf8mb4;")
    migrations = ROOT / "src/main/resources/db"
    for path in sorted(migrations.glob("*.sql"), key=lambda p: (p.name != "init-invite.sql", p.name)):
        db(f"USE {schema};\n" + path.read_text().replace("invite_p1_dev", schema))
    # In a database-level grant, underscore is a wildcard. Escape the literal schema.
    grant_schema = schema.replace("_", r"\_")
    db(f"GRANT SELECT, INSERT, UPDATE, DELETE ON `{grant_schema}`.* TO 'invite_web'@'%';")
    log = docker("exec","jiyao-demo-broker-1","sh","mqadmin","updateTopic",
                 "-n","namesrv:9876","-b","127.0.0.1:11911","-t",topic(r),"-r","4","-w","4")
    if "success" not in log:
        raise SystemExit("创建演示 Topic 失败，继续使用原轮次。")
    name = redis_name(r)
    docker("run","-d","--name",name,"--label",LABEL+"="+COMPOSE,
           "-p","127.0.0.1::6379","-v",name+":/data","redis:7-alpine",
           "redis-server","--appendonly","yes","--maxmemory-policy","noeviction")
    # Publish the pointer only when all three new stores are ready.
    for _ in range(30):
        pong = subprocess.run(["docker","exec",name,"redis-cli","PING"],capture_output=True,text=True)
        if pong.stdout.strip() == "PONG":
            break
        time.sleep(.2)
    else:
        raise SystemExit("新 Redis 未就绪，继续使用原轮次。")
    temporary = STATE / ("round-" + r + ".tmp")
    temporary.write_text(r+"\n")
    temporary.replace(ACTIVE)
    if old:
        docker("stop",redis_name(old))
    print(f"已切换到空白演示轮次 {r}。旧轮次数据保留。请运行 sh scripts/web-demo.sh start。")


def stop_app(r):
    # Only signal the runtime jar from this checkout on the fixed demo port.
    lookup = subprocess.run(["lsof","-nP","-t","-iTCP:8082","-sTCP:LISTEN"],capture_output=True,text=True)
    if lookup.returncode == 1 and not lookup.stdout.strip():
        print("8082 没有运行中的演示后端。")
        return
    pid = lookup.stdout.strip()
    if not pid.isdigit():
        raise SystemExit("无法确认演示进程。")
    cwd = subprocess.check_output(["lsof","-a","-p",pid,"-d","cwd","-Fn"],text=True).splitlines()
    args = shlex.split(subprocess.check_output(["ps","-p",pid,"-o","command="],text=True))
    if ("n"+str(ROOT) not in cwd or "-jar" not in args
            or "--invite.messaging.topic="+topic(r) not in args):
        raise SystemExit("8082 进程与当前演示轮次不匹配，取消停止。")
    jar = Path(args[args.index("-jar")+1]).resolve()
    if jar.parent != STATE or not re.fullmatch(r"invite-[0-9a-f]{64}\.jar",jar.name):
        raise SystemExit("当前进程使用的 JAR 不属于本演示目录。")
    os.kill(int(pid),signal.SIGTERM)
    for _ in range(75):
        try:
            os.kill(int(pid),0)
        except ProcessLookupError:
            print("本轮演示后端已停止。")
            return
        time.sleep(.2)
    raise SystemExit("演示后端仍在关闭，请稍后再重置。")


def main():
    action = sys.argv[1]
    validate_stack()
    lock = (STATE / "round.lock").open("a+")
    if action in ("start", "reset"):
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise SystemExit("演示后端正在运行或轮次正在切换。请先停止演示后端。")
    r = round_id()
    if action == "stop-app":
        stop_app(r)
        return
    if action == "reset":
        reset(r)
        return
    name = check_round_redis(r)
    if action == "code":
        code = docker("exec", name, "redis-cli", "--raw", "GET", "invite:p1:login:code:" + sys.argv[2])
        if not code:
            raise SystemExit("当前手机号没有有效验证码。请在登录页点击「获取验证码」，再运行这条命令。")
        print(code)
        return
    if action == "stop-round":
        if r:
            docker("stop",name)
        return
    if action != "start":
        raise SystemExit("Unknown action")
    if r:
        docker("start",name)
    port = docker("port",name,"6379/tcp")
    if not re.fullmatch(r"127\.0\.0\.1:\d+",port):
        raise SystemExit("Redis 端口需要只绑定本机。")
    schema = "invite_web_round_" + r if r else "invite_p1_dev"
    os.environ.update(INVITE_REDIS_HOST="127.0.0.1",INVITE_REDIS_DATABASE="0",
                      INVITE_REDIS_PORT=port.split(":")[-1],
                      SPRING_DATASOURCE_URL=f"jdbc:mysql://127.0.0.1:18306/{schema}?useUnicode=true&characterEncoding=utf8&serverTimezone=UTC")
    args=["java","-Duser.timezone=UTC","-jar",sys.argv[2],"--invite.messaging.topic="+topic(r)]
    if r:
        args.extend(["--invite.messaging.consumer-group="+topic(r)+"C",
                     "--invite.messaging.producer-group="+topic(r)+"P"])
    os.set_inheritable(lock.fileno(),True)
    os.execvp("java",args)


if __name__ == "__main__":
    main()
