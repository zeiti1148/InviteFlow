"""Create demo fixtures through the isolated demo's normal authenticated APIs."""

from datetime import datetime, timedelta, timezone
import json
from pathlib import Path
import subprocess
from urllib.request import Request, urlopen

ROOT = Path(__file__).resolve().parents[1]
PHONE = "13800138000"
URL = "http://127.0.0.1:8082"
token = ""


def api(path, body=None, post=False):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["authorization"] = token
    request = Request(
        URL + path,
        headers=headers,
        method="POST" if post or body is not None else "GET",
        data=json.dumps(body).encode() if body is not None else None,
    )
    with urlopen(request, timeout=15) as response:
        result = json.load(response)
    if not result["success"]:
        raise RuntimeError(result.get("errorMsg"))
    return result.get("data")


def main():
    global token
    # This tool is intentionally tied to the isolated demo and its Redis challenge.
    api("/user/code?phone=" + PHONE, post=True)
    code = subprocess.check_output(
        ["sh", str(ROOT / "scripts/web-demo.sh"), "code", PHONE], text=True
    ).strip()
    token = api("/user/login", {"phone": PHONE, "code": code})
    try:
        now = datetime.now(timezone.utc)

        def at(delta):
            return (
                (now + timedelta(days=delta))
                .replace(tzinfo=None, microsecond=0)
                .isoformat()
            )

        fixtures = [
            ("开发者沙盒", [("秋季封闭测试", -14, -7, 12)]),
            ("设计协作空间", [("下一期设计伙伴", 7, 35, 20)]),
            ("文档共创空间", [("社区贡献者招募", -1, 60, 24)]),
            (
                "即邀体验计划",
                [("第二轮体验席位", -1, 60, 16), ("公开体验席位", -1, 60, 30)],
            ),
        ]
        apps = {row["name"]: row["id"] for row in api("/api/apps/mine")}
        for name, batches in fixtures:
            app = apps.get(name) or api("/api/apps", {"name": name})["id"]
            path = f"/api/apps/{app}/batches"
            existing = {b["name"]: b for b in api(path)}
            for batch_name, start, end, total in batches:
                batch = existing.get(batch_name) or api(
                    path,
                    {
                        "name": batch_name,
                        "total": total,
                        "activationSeconds": 3600,
                        "opensAt": at(start),
                        "closesAt": at(end),
                    },
                )
                if batch["status"] == "DRAFT":
                    api(f"{path}/{batch['id']}/publish", post=True)
        print("演示批次就绪。开发者手机号 " + PHONE)
    finally:
        api("/user/logout", post=True)


if __name__ == "__main__":
    main()
