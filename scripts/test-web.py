"""Run Playwright on fresh SQL/Redis/MQ namespaces, through a second Java and Vite process."""

from contextlib import ExitStack
import base64
import os
from pathlib import Path
import secrets
import socket
import subprocess as sp
import time
import urllib.error
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
FRONT = ROOT / "frontend"
DB = ROOT / "src/main/resources/db"
STAMP = secrets.token_hex(5)
SCHEMA = "invite_web_it_" + STAMP
REDIS = "invite-web-it-" + STAMP
TOPIC = "InviteWebIT_" + STAMP
STAGE = ROOT / ".local/web-demo" / ("it-" + STAMP)


def mysql(sql):
    sp.run(
        [
            "docker",
            "exec",
            "-i",
            "jiyao-demo-mysql-1",
            "sh",
            "-c",
            'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot --default-character-set=utf8mb4',
        ],
        input=sql,
        text=True,
        check=True,
        stdout=sp.DEVNULL,
    )


def port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def wait(url, status):
    for _ in range(100):
        try:
            with urllib.request.urlopen(url, timeout=1) as result:
                if result.status == status:
                    return
        except urllib.error.HTTPError as error:
            if error.code == status:
                return
        except OSError:
            pass
        time.sleep(0.25)
    raise RuntimeError("Service unavailable: " + url)


def stop(process):
    process.terminate()
    try:
        process.wait(timeout=12)
    except sp.TimeoutExpired:
        process.kill()
        process.wait()


def main():
    STAGE.mkdir(parents=True)
    password = secrets.token_hex(24)
    account = "wi_" + STAMP
    with ExitStack() as stack:
        mysql(f"CREATE DATABASE {SCHEMA} CHARACTER SET utf8mb4;")
        for file in sorted(
            DB.glob("*.sql"), key=lambda p: (p.name != "init-invite.sql", p.name)
        ):
            mysql(
                f"USE {SCHEMA};\n" + file.read_text().replace("invite_p1_dev", SCHEMA)
            )
        mysql(
            f"CREATE USER '{account}'@'%' IDENTIFIED BY '{password}'; GRANT SELECT,INSERT,UPDATE,DELETE ON {SCHEMA}.* TO '{account}'@'%';"
        )
        stack.callback(mysql, f"DROP USER '{account}'@'%';")
        sp.run(
            [
                "docker",
                "run",
                "-d",
                "--rm",
                "--name",
                REDIS,
                "-p",
                "127.0.0.1::6379",
                "redis:7-alpine",
            ],
            check=True,
            stdout=sp.DEVNULL,
        )
        stack.callback(sp.run, ["docker", "stop", REDIS], stdout=sp.DEVNULL)
        redis_port = (
            sp.check_output(["docker", "port", REDIS, "6379/tcp"], text=True)
            .strip()
            .split(":")[-1]
        )
        topic_log = sp.check_output(
            [
                "docker",
                "exec",
                "jiyao-demo-broker-1",
                "sh",
                "mqadmin",
                "updateTopic",
                "-n",
                "namesrv:9876",
                "-b",
                "127.0.0.1:11911",
                "-t",
                TOPIC,
                "-r",
                "4",
                "-w",
                "4",
            ],
            text=True,
        )
        if "success" not in topic_log:
            raise RuntimeError("Could not create test topic")
        backend = port()
        base = f"http://127.0.0.1:{backend}"
        env = dict(
            os.environ,
            INVITE_DB_USER=account,
            INVITE_DB_PASSWORD=password,
            SPRING_DATASOURCE_URL=f"jdbc:mysql://127.0.0.1:18306/{SCHEMA}?serverTimezone=UTC&characterEncoding=utf8",
            INVITE_REDIS_PORT=redis_port,
            INVITE_NAMESERVER="127.0.0.1:19876",
            INVITE_DISPLAY_ENABLED="true",
            INVITE_CODE_KEY=base64.b64encode(os.urandom(32)).decode(),
        )
        java = sp.Popen(
            [
                "java",
                "-Duser.timezone=UTC",
                "-jar",
                str(ROOT / "target/hm-dianping-0.0.1-SNAPSHOT.jar"),
                f"--server.port={backend}",
                f"--invite.messaging.topic={TOPIC}",
                f"--invite.messaging.consumer-group={TOPIC}C",
                f"--invite.messaging.producer-group={TOPIC}P",
            ],
            env=env,
            stdout=stack.enter_context((STAGE / "java.log").open("w")),
            stderr=sp.STDOUT,
        )
        stack.callback(stop, java)
        wait(base + "/user/me", 401)
        ui = port()
        vite = sp.Popen(
            [str(FRONT / "node_modules/.bin/vite"), "--port", str(ui)],
            cwd=FRONT,
            env=dict(os.environ, INVITE_BACKEND_URL=base),
            stdout=stack.enter_context((STAGE / "vite.log").open("w")),
            stderr=sp.STDOUT,
        )
        stack.callback(stop, vite)
        url = f"http://127.0.0.1:{ui}"
        wait(url, 200)
        print(
            f"Evidence {STAGE}\nSQL {SCHEMA} / Redis {REDIS} / MQ {TOPIC}", flush=True
        )
        env = dict(
            os.environ,
            WEB_IT_URL=url,
            WEB_IT_REDIS=REDIS,
            WEB_IT_DB=SCHEMA,
            WEB_IT_OUTPUT=str(STAGE),
        )
        with (STAGE / "playwright.log").open("w") as log:
            process = sp.Popen(
                ["npm", "run", "test:e2e"],
                cwd=FRONT,
                env=env,
                stdout=sp.PIPE,
                stderr=sp.STDOUT,
                text=True,
            )
            for line in process.stdout:
                print(line, end="", flush=True)
                log.write(line)
            if process.wait():
                raise SystemExit(process.returncode)


if __name__ == "__main__":
    main()
