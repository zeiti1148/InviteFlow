import {
  expect,
  test as base,
  chromium,
  type BrowserContext,
  type Page,
} from "@playwright/test";
import { execFileSync, spawn } from "node:child_process";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { parse } from "lossless-json";

const test = base.extend<{ openProfile: () => Promise<BrowserContext> }>({
  openProfile: async ({}, use) => {
    const profile = mkdtempSync(join(tmpdir(), "jiyao-chrome-"));
    let live: BrowserContext | undefined;
    try {
      await use(async () => {
        await live?.close();
        live = await chromium.launchPersistentContext(profile, {
          channel: "chrome",
          headless: true,
          baseURL: process.env.WEB_IT_URL,
          viewport: { width: 1440, height: 950 },
        });
        return live;
      });
    } finally {
      await live?.close();
      rmSync(profile, { recursive: true, force: true });
    }
  },
});

const redis = (...args: string[]) =>
  execFileSync(
    "docker",
    ["exec", process.env.WEB_IT_REDIS!, "redis-cli", "--raw", ...args],
    { encoding: "utf8" },
  ).trim();
const sql = (query: string) =>
  execFileSync(
    "docker",
    [
      "exec",
      "-i",
      "jiyao-demo-mysql-1",
      "sh",
      "-c",
      'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot -N -B "$1"',
      "sh",
      process.env.WEB_IT_DB!,
    ],
    { encoding: "utf8", input: query },
  ).trim();
const assertions: string[] = [];
async function call(page: Page, path: string, method = "GET", body?: object) {
  const token = await page.evaluate(() =>
    localStorage.getItem("jiyao.session"),
  );
  const resp = await page.request.fetch(path, {
    method,
    headers: token ? { authorization: token } : {},
    data: body,
  });
  const raw = await resp.text();
  const value = raw
    ? (parse(raw, undefined, (t) =>
        Number.isSafeInteger(Number(t)) ? Number(t) : t,
      ) as { data: any; errorMsg?: string })
    : null;
  return { status: resp.status(), data: value?.data, reason: value?.errorMsg };
}
async function login(page: Page, phone: string) {
  await page.goto("/");
  await page.getByLabel("手机号").fill(phone);
  await page.getByRole("button", { name: "获取验证码" }).click();
  await expect(page.getByText(/验证码已生成/)).toBeVisible();
  const otp = redis("GET", "invite:p1:login:code:" + phone);
  expect(otp).toMatch(/^\d{6}$/);
  await page.getByPlaceholder("6 位验证码").fill(otp);
  await page.getByRole("button", { name: "登录工作台" }).click();
  await expect(page.getByRole("heading", { name: "领取大厅" })).toBeVisible();
}
function batchInput(name: string, seconds = 300, start = -60000, end = 600000) {
  const iso = (delta: number) =>
    new Date(Date.now() + delta).toISOString().slice(0, 19);
  return {
    name,
    total: 1,
    activationSeconds: seconds,
    opensAt: iso(start),
    closesAt: iso(end),
  };
}
async function publish(
  page: Page,
  app: number,
  body: ReturnType<typeof batchInput>,
) {
  const created = await call(
    page,
    "/api/apps/" + app + "/batches",
    "POST",
    body,
  );
  expect(created.status).toBe(200);
  const id = created.data.id;
  expect(
    (
      await call(
        page,
        "/api/apps/" + app + "/batches/" + id + "/publish",
        "POST",
      )
    ).status,
  ).toBe(200);
  return id;
}
async function holdApp(app: number) {
  const gate = spawn("docker", [
    "exec",
    "-i",
    "jiyao-demo-mysql-1",
    "sh",
    "-c",
    'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot -N -B --unbuffered "$1"',
    "sh",
    process.env.WEB_IT_DB!,
  ]);
  const locked = new Promise<void>((resolve, reject) => {
    gate.stdout.on("data", (chunk) => {
      if (String(chunk).includes("IT_READY")) resolve();
    });
    gate.once("error", reject);
    gate.once("exit", (code) =>
      reject(new Error("Fixture lock exited " + code)),
    );
  });
  gate.stdin.write(
    "START TRANSACTION; SELECT id FROM invite_app WHERE id=" +
      app +
      " FOR UPDATE; SELECT 'IT_READY';\n",
  );
  await locked;
  return () => gate.stdin.end("COMMIT;\n");
}
test("真实领取、权限、激活与到期回收", async ({ page, browser }) => {
  const consoleErrors: string[] = [],
    pageErrors: string[] = [];
  page.on("pageerror", (err) => pageErrors.push(err.message));
  page.on("console", (m) => {
    if (m.type() === "error") consoleErrors.push(m.text());
  });
  await login(page, "13800138101");
  const output = process.env.WEB_IT_OUTPUT!;
  await page.getByRole("link", { name: "开发者管理", exact: true }).click();
  await page.getByRole("button", { name: "创建应用" }).click();
  await page.getByLabel("应用名称").fill("协作空间");
  await page.getByRole("button", { name: "保存应用" }).click();
  await page.getByRole("button", { name: "创建批次" }).click();
  await page.getByLabel("批次名称").fill("首轮体验");
  await page.getByLabel("发放名额").fill("1");
  await page.getByRole("button", { name: "保存草稿" }).click();
  await expect(page.getByText("草稿", { exact: true })).toBeVisible();
  expect((await call(page, "/api/catalog")).data).toHaveLength(0);
  await page.getByRole("button", { name: "发布", exact: true }).click();
  await expect(page.getByText("批次已发布，可在领取大厅查看")).toBeVisible();
  const app = (await call(page, "/api/apps/mine")).data[0].id;
  const batch = (await call(page, "/api/catalog")).data[0].id;
  const other = await publish(page, app, batchInput("第二批"));
  const future = await publish(
    page,
    app,
    batchInput("下周开放", 300, 3600000, 7200000),
  );
  const closed = await publish(
    page,
    app,
    batchInput("往期体验", 300, -7200000, -3600000),
  );
  await publish(page, app, batchInput("即将截止", 300, -60000, 6500));
  await page.getByRole("button", { name: "刷新批次" }).click();
  const ownerStatus = (name: string) =>
    page.getByRole("row").filter({ hasText: name }).getByRole("cell").nth(1);
  await expect(ownerStatus("往期体验")).toHaveText("已结束");
  await expect(ownerStatus("即将截止")).toHaveText("已发布");
  await expect(ownerStatus("即将截止")).toHaveText("已结束", { timeout: 12000 });
  for (const [id, name] of [
    [future, "未开始"],
    [closed, "已结束"],
  ]) {
    await page.goto("/batch/" + id);
    await expect(
      page.getByRole("button", { name, exact: true }),
    ).toBeDisabled();
    expect(
      (await call(page, "/api/batches/" + id + "/claims", "POST")).reason,
    ).toBe("CLOSED");
  }
  assertions.push(
    "owner UI create, draft hidden, publish, future and closed windows",
  );
  await page.getByRole("link", { name: "领取大厅", exact: true }).click();
  await expect(
    page.getByRole("row").filter({ hasText: "首轮体验" }),
  ).toBeVisible();
  await page.screenshot({ path: join(output, "catalog.png") });
  await page
    .getByRole("row")
    .filter({ hasText: "首轮体验" })
    .getByRole("link")
    .click();
  await page.getByRole("button", { name: "读取展示详情" }).click();
  await expect(page.getByText(/协作空间 \/ 首轮体验/)).toBeVisible();
  const stranger = await browser.newPage({ baseURL: process.env.WEB_IT_URL });
  await login(stranger, "13800138102");
  await stranger.goto("/batch/" + batch);
  await expect(
    stranger.getByRole("button", { name: "领取邀请码" }),
  ).toBeEnabled();
  // Hold only this isolated test application's row lock. Lua can still accept the
  // request while the real consumer waits; releasing the read fence resumes issuance.
  const release = await holdApp(app);
  try {
    const ack = page.waitForResponse(
      (r) => r.url().endsWith("/claims") && r.request().method() === "POST",
    );
    await page.getByRole("button", { name: "领取邀请码" }).click();
    const response = await ack;
    expect(response.status()).toBe(202);
    expect(await response.text()).toContain('"PENDING"');
    await expect(page.getByText(/正在查询异步发码结果/)).toBeVisible();
    await page.reload();
    await expect(page.getByText(/正在查询异步发码结果/)).toBeVisible();
    await page.getByRole("link", { name: "我的邀请码", exact: true }).click();
    await page.getByRole("link", { name: "查询受理结果" }).click();
    await expect(page.getByText(/正在查询异步发码结果/)).toBeVisible();
  } finally {
    release();
  }
  await expect(page.getByRole("heading", { name: "发放成功" })).toBeVisible();
  const claim = page.url().split("/").pop()!;
  expect(BigInt(claim)).toBeGreaterThan(BigInt(Number.MAX_SAFE_INTEGER));
  await page.reload();
  await expect(page.getByRole("button", { name: "激活资格" })).toBeVisible();
  const repeat = await call(page, "/api/batches/" + batch + "/claims", "POST");
  expect(String(repeat.data.claimId)).toBe(claim);
  expect(
    (await call(page, "/api/batches/" + other + "/claims", "POST")).reason,
  ).toBe("OCCUPIED");
  await page.goto("/batch/" + batch);
  await expect(
    page.getByRole("link", { name: "查看已领取记录" }),
  ).toBeVisible();
  await page.goto("/batch/" + other);
  await expect(
    page.getByRole("button", { name: "已占用该应用名额" }),
  ).toBeDisabled();
  await page.getByRole("link", { name: "我的邀请码", exact: true }).click();
  await page.getByRole("link", { name: "查看邀请码" }).click();
  const issued = (await call(page, "/api/claims/" + claim)).data;
  expect(issued.code).toMatch(/^[A-Za-z0-9_-]{32}$/);
  await page.getByRole("button", { name: "激活资格" }).click();
  await expect(page.getByText("已激活", { exact: true })).toBeVisible();
  const activation = await call(page, "/api/codes/activate", "POST", {
    appId: String(app),
    code: issued.code,
  });
  expect(activation.status).toBe(200);
  expect(String(activation.data.claim_id)).toBe(claim);
  expect((await call(page, "/api/me/qualifications")).data).toHaveLength(1);
  expect(
    sql("SELECT reserved,activated FROM issue_batch WHERE id=" + batch),
  ).toBe("0\t1");
  expect(
    sql("SELECT COUNT(*) FROM personal_code WHERE claim_id=" + claim),
  ).toBe("1");
  expect(
    redis("GET", "invite:p1:{app:" + app + "}:batch:" + batch + ":stock"),
  ).toBe("0");
  assertions.push(
    "202 PENDING, real MQ issuance, exact 64-bit ID, refresh, duplicate ID, cross-batch 409, activation and idempotent qualification, SQL/Redis agree",
  );
  await stranger.getByRole("button", { name: "领取邀请码" }).click();
  await expect(stranger.getByRole("alert")).toContainText("本批次名额已领完");
  expect((await call(stranger, "/api/me/claims")).data).toHaveLength(0);
  expect((await call(stranger, "/api/claims/" + claim)).status).toBe(404);
  expect((await call(stranger, "/api/apps/" + app + "/batches")).status).toBe(
    404,
  );
  expect(
    (
      await call(
        stranger,
        "/api/apps/" + app + "/batches/" + batch + "/publish",
        "POST",
      )
    ).status,
  ).toBe(404);
  expect(
    (
      await call(stranger, "/api/codes/activate", "POST", {
        appId: String(app),
        code: issued.code,
      })
    ).status,
  ).toBe(404);
  expect(
    (await call(stranger, "/api/batches/" + batch + "/claims", "POST")).reason,
  ).toBe("SOLD_OUT");
  await stranger.goto("/batch/" + batch);
  await expect(
    stranger.getByRole("button", { name: "名额已满" }),
  ).toBeDisabled();
  assertions.push(
    "sold out, private claims, owner protection, wrong-user activation",
  );
  const quickApp = (await call(page, "/api/apps", "POST", { name: "短期测试" }))
    .data.id;
  const quick = await publish(page, quickApp, batchInput("过期回收", 5));
  await stranger.goto("/batch/" + quick);
  await stranger.getByRole("button", { name: "领取邀请码" }).click();
  await expect(
    stranger.getByRole("heading", { name: "发放成功" }),
  ).toBeVisible();
  const quickId = stranger.url().split("/").pop()!;
  const shortCode = (await call(stranger, "/api/claims/" + quickId)).data.code;
  await expect
    .poll(
      async () =>
        (await call(stranger, "/api/claims/" + quickId)).data.codeStatus,
      { timeout: 75000 },
    )
    .toBe("EXPIRED");
  await stranger.reload();
  await expect(stranger.getByText("已过期", { exact: true })).toBeVisible();
  expect(
    (
      await call(stranger, "/api/codes/activate", "POST", {
        appId: String(quickApp),
        code: shortCode,
      })
    ).status,
  ).toBe(409);
  await expect
    .poll(() =>
      redis(
        "GET",
        "invite:p1:{app:" + quickApp + "}:batch:" + quick + ":stock",
      ),
    )
    .toBe("1");
  expect(
    sql("SELECT reserved,activated FROM issue_batch WHERE id=" + quick),
  ).toBe("0\t0");
  assertions.push(
    "real expiry, expired activation rejected, Redis capacity restored and MySQL reservation released",
  );
  await page.goto("/architecture");
  await expect(
    page.getByRole("heading", { name: "领取与发码链路" }),
  ).toBeVisible();
  await page.setViewportSize({ width: 390, height: 844 });
  await page.getByRole("button", { name: "展开导航" }).click();
  await page.getByRole("link", { name: "领取大厅", exact: true }).click();
  await expect(page.getByRole("heading", { name: "领取大厅" })).toBeVisible();
  expect(
    await page.evaluate(
      () => document.documentElement.scrollWidth <= innerWidth,
    ),
  ).toBe(true);
  await page.screenshot({ path: join(output, "mobile.png") });
  expect(pageErrors).toEqual([]);
  expect(consoleErrors).toEqual([]);
  const oldToken = await stranger.evaluate(() =>
    localStorage.getItem("jiyao.session"),
  );
  await stranger.getByRole("button", { name: "退出登录" }).click();
  await expect(
    stranger.getByRole("heading", { name: "登录即邀" }),
  ).toBeVisible();
  expect(
    (
      await stranger.request.get("/user/me", {
        headers: { authorization: oldToken! },
      })
    ).status(),
  ).toBe(401);
  await stranger.close();
  assertions.push(
    "architecture, mobile navigation, no page overflow or unexpected console errors, logout revokes session",
  );
  writeFileSync(
    join(output, "checks.json"),
    JSON.stringify(
      { app, batch, claim, quickId, assertions, pageErrors, consoleErrors },
      null,
      2,
    ),
  );
});
test("错误提示、无效会话与网络恢复", async ({ page, context }) => {
  expect((await page.request.get("/api/catalog")).status()).toBe(401);
  await page.goto("/");
  await page.screenshot({
    path: join(process.env.WEB_IT_OUTPUT!, "login.png"),
  });
  await page.getByLabel("手机号").fill("13800138103");
  await page.getByPlaceholder("6 位验证码").fill("123456");
  await page.getByRole("button", { name: "登录工作台" }).click();
  await expect(page.getByRole("alert")).toHaveText("验证码错误");
  await login(page, "13800138103");
  await context.setOffline(true);
  await page.getByRole("button", { name: "刷新", exact: true }).click();
  await expect(page.getByRole("alert")).toContainText("无法连接服务");
  await context.setOffline(false);
  await page.getByRole("button", { name: "重试" }).click();
  await expect(page.getByRole("button", { name: "下一页" })).toBeVisible();
  const token = await page.evaluate(() =>
    localStorage.getItem("jiyao.session"),
  );
  redis("DEL", "invite:p1:login:token:" + token);
  await page.reload();
  await expect(page.getByText("登录已失效，请重新登录")).toBeVisible();
});

test("展示限流提示与恢复", async ({ page }) => {
  await login(page, "13800138104");
  const app = (await call(page, "/api/apps", "POST", { name: "限流验收" })).data
    .id;
  const batch = await publish(page, app, batchInput("展示限流"));
  await page.goto("/batch/" + batch);
  await expect(
    page.getByRole("button", { name: "读取展示详情" }),
  ).toBeVisible();
  // Default display policy permits 12 requests per user in one second.
  const reads = await Promise.all(
    Array.from({ length: 13 }, () => call(page, "/api/apps/" + app)),
  );
  expect(reads.some((r) => r.status === 429)).toBe(true);
  await page.getByRole("button", { name: "读取展示详情" }).click();
  const alert = page.getByRole("alert");
  await expect(alert).toContainText("请求频率超限");
  await page.screenshot({ path: join(process.env.WEB_IT_OUTPUT!, "08-rate-limit.png") });
  writeFileSync(join(process.env.WEB_IT_OUTPUT!, "rate.json"), JSON.stringify({
    app, batch, http: reads.map(r => r.status), alert: await alert.innerText()
  }, null, 2));
  await expect(async () => {
    await page.getByRole("button", { name: "读取展示详情" }).click();
    await expect(page.getByText(/限流验收 \/ 展示限流/)).toBeVisible({
      timeout: 500,
    });
  }).toPass({ timeout: 5000 });
});

test("双账号端到端验收与落库前恢复", async ({
  page: owner,
  browser,
  openProfile,
}) => {
  const out = process.env.WEB_IT_OUTPUT!;
  const name = "双账号测试空间",
    batchName = "最终验收席位";
  const errors: string[] = [];
  const watch = (page: Page) => {
    page.on("pageerror", (e) => errors.push(e.message));
    page.on("console", (m) => {
      if (m.type() === "error")
        errors.push(m.text() + " " + m.location().url.split("?")[0]);
    });
  };
  watch(owner);
  await login(owner, "13800138201");
  const nav = (page: Page, name: string) =>
    page
      .getByRole("navigation")
      .getByRole("link", { name, exact: true })
      .click();
  await nav(owner, "开发者管理");
  await owner.getByRole("button", { name: "创建应用" }).click();
  await owner.getByLabel("应用名称").fill("取消的应用");
  await owner.getByRole("button", { name: "取消" }).click();
  expect((await call(owner, "/api/apps/mine")).data).toHaveLength(0);
  for (const appName of ["管理页切换测试", name]) {
    await owner.getByRole("button", { name: "创建应用" }).click();
    await owner.getByLabel("应用名称").fill(appName);
    await owner.getByRole("button", { name: "保存应用" }).click();
    await expect(
      owner.getByRole("combobox").locator("option:checked"),
    ).toHaveText(appName);
  }
  const app = Number(await owner.getByRole("combobox").inputValue());
  await owner.getByRole("button", { name: "创建批次" }).click();
  await owner.getByLabel("批次名称").fill(batchName);
  await owner.getByLabel("发放名额").fill("1");
  const end = owner.getByLabel("结束时间（本地）"),
    validEnd = await end.inputValue();
  await end.fill("2020-01-01T11:00");
  await owner.getByRole("button", { name: "保存草稿" }).click();
  await expect(owner.getByRole("alert")).toContainText(
    "结束时间须晚于开放时间",
  );
  await end.fill(validEnd);
  await expect(owner.getByRole("alert")).toHaveCount(0);
  await owner.screenshot({ path: join(out, "01-batch-form.png") });
  await owner.getByRole("button", { name: "保存草稿" }).click();
  const row = owner.getByRole("row").filter({ hasText: batchName });
  await expect(row).toContainText("草稿");
  await owner.getByRole("combobox").selectOption({ label: "管理页切换测试" });
  await expect(owner.getByText(/该应用尚无批次/)).toBeVisible();
  await owner.getByRole("combobox").selectOption({ label: name });
  await row.getByRole("button", { name: "发布", exact: true }).click();
  await expect(row.getByText("已发布", { exact: true }).first()).toBeVisible();
  await owner.screenshot({ path: join(out, "02-owner-published.png") });
  await row.getByRole("link", { name: "查看批次" }).click();
  await expect(owner.getByRole("heading", { name: batchName })).toBeVisible();
  await nav(owner, "开发者管理");
  await owner.getByRole("combobox").selectOption({ label: name });
  const batch = (await call(owner, "/api/apps/" + app + "/batches")).data[0].id;
  let context = await openProfile();
  let user = await context.newPage();
  watch(user);
  let submissions = 0;
  const countSubmissions = (ctx: BrowserContext) =>
    ctx.on("request", (r) => {
      if (r.method() === "POST" && r.url().endsWith("/claims")) submissions++;
    });
  countSubmissions(context);
  await login(user, "13800138202");
  await user.getByLabel("搜索应用或批次").fill(name);
  await user.getByRole("button", { name: "搜索", exact: true }).click();
  await user
    .getByRole("row")
    .filter({ hasText: batchName })
    .getByRole("link")
    .click();
  await user.getByRole("button", { name: "读取展示详情" }).click();
  await expect(
    user.getByText(name + " / " + batchName, { exact: false }),
  ).toBeVisible();
  const stock = "invite:p1:{app:" + app + "}:batch:" + batch + ":stock";
  const userId = (await call(user, "/user/me")).data.id;
  const slot = "invite:p1:{app:" + app + "}:user:" + userId;
  const release = await holdApp(app);
  const checkpoints: object[] = [];
  let claim = "",
    reservation = "";
  async function pending(step: string) {
    await expect(user.getByText(/正在查询异步发码结果/)).toBeVisible();
    expect(user.url().split("/").pop()).toBe(claim);
    expect((await call(user, "/api/claims/" + claim)).data.status).toBe(
      "PENDING",
    );
    expect(sql("SELECT COUNT(*) FROM invite_claim WHERE id=" + claim)).toBe(
      "0",
    );
    expect(sql("SELECT COUNT(*) FROM personal_code WHERE claim_id=" + claim)).toBe("0");
    expect(redis("GET", stock)).toBe("0");
    expect(redis("GET", slot)).toBe(reservation);
    expect(
      redis("HGET", "invite:p1:async:history:" + batch, String(userId)),
    ).toBe(claim);
    checkpoints.push({
      step,
      claim,
      mysqlRows: 0,
      personalCodes: 0,
      redisRemaining: 0,
      sameReservation: true,
    });
  }
  try {
    const accepted = user.waitForResponse(r => r.request().method() === "POST" &&
      r.url().endsWith("/api/batches/" + batch + "/claims"));
    await user.getByRole("button", { name: "领取邀请码" }).click();
    const receipt = await accepted;
    expect(receipt.status()).toBe(202);
    await expect(user).toHaveURL(/\/claims\/\d+$/);
    claim = user.url().split("/").pop()!;
    expect(await receipt.text()).toContain(claim);
    reservation = redis("GET", slot);
    expect(reservation).not.toBe("");
    await pending("受理");
    await owner.getByRole("button", { name: "刷新批次" }).click();
    await expect(owner.getByText("正在读取…")).toBeVisible();
    await expect(
      owner.getByRole("button", { name: "刷新批次" }),
    ).toBeDisabled();
    await user.reload();
    await pending("刷新");
    await user.close();
    user = await context.newPage();
    watch(user);
    await user.goto("/wallet");
    await user.getByRole("link", { name: "查询受理结果" }).click();
    await pending("关闭标签再打开");
    context = await openProfile();
    countSubmissions(context);
    user = await context.newPage();
    watch(user);
    await user.goto("/wallet");
    await user.getByRole("link", { name: "查询受理结果" }).click();
    await pending("退出 Chrome 进程后用原配置重新启动");
    await user.getByRole("button", { name: "退出登录" }).click();
    await expect(user.getByRole("heading", { name: "登录即邀" })).toBeVisible();
    await login(user, "13800138202");
    await nav(user, "我的邀请码");
    await user.getByRole("link", { name: "查询受理结果" }).click();
    await pending("退出并重新登录");
    await user.screenshot({ path: join(out, "03-pending-restored.png") });
    const clean = await browser.newContext({ baseURL: process.env.WEB_IT_URL });
    countSubmissions(clean);
    user = await clean.newPage();
    watch(user);
    await context.close();
    await login(user, "13800138202");
    await nav(user, "我的邀请码");
    await user
      .getByRole("link", { name: "按批次找回领取" })
      .click({ timeout: 3500 });
    await user
      .getByRole("row")
      .filter({ hasText: batchName })
      .getByRole("link", { name: "查看领取结果" })
      .click();
    await pending("全新浏览器会话按批次找回");
    expect(submissions).toBe(1);
  } finally {
    release();
  }
  await expect(user.getByRole("heading", { name: "发放成功" })).toBeVisible();
  await nav(user, "我的邀请码");
  await user.getByRole("link", { name: "查看邀请码" }).click();
  await user.context().grantPermissions(["clipboard-read", "clipboard-write"]);
  await user.getByRole("button", { name: "复制邀请码" }).click();
  await expect(user.getByText("已复制邀请码", { exact: true })).toBeVisible();
  const copied = await user.evaluate(
    async () =>
      (await navigator.clipboard.readText()) ===
      document.querySelector(".code-card code")?.textContent,
  );
  expect(copied).toBe(true);
  await user.getByRole("button", { name: "激活资格" }).click();
  await expect(user.getByText("已激活", { exact: true })).toBeVisible();
  await user.screenshot({
    path: join(out, "04-activated.png"),
    mask: [user.locator(".code-card")],
  });
  await owner
    .getByRole("button", { name: "刷新批次" })
    .click({ timeout: 3500 });
  await expect(
    row.getByRole("cell", { name: "1 / 0 / 1", exact: true }),
  ).toBeVisible();
  await owner.screenshot({ path: join(out, "05-owner-settled.png") });
  await nav(owner, "技术架构");
  await expect(
    owner.getByRole("heading", { name: "领取与发码链路" }),
  ).toBeVisible();
  await owner.screenshot({ path: join(out, "06-architecture.png") });
  expect(sql("SELECT COUNT(*) FROM invite_claim WHERE batch_id=" + batch)).toBe(
    "1",
  );
  expect(
    sql("SELECT COUNT(*) FROM personal_code WHERE claim_id=" + claim),
  ).toBe("1");
  expect(sql("SELECT COUNT(*) FROM app_slot WHERE claim_id=" + claim)).toBe(
    "1",
  );
  expect(
    sql("SELECT COUNT(*) FROM user_app_qualification WHERE claim_id=" + claim),
  ).toBe("1");
  expect(redis("GET", stock)).toBe("0");
  await owner.setViewportSize({ width: 390, height: 844 });
  await owner.goto("/developer");
  await owner.getByRole("combobox").selectOption({ label: name });
  await expect(row).toContainText(batchName);
  expect(
    await owner.evaluate(
      () => document.documentElement.scrollWidth <= innerWidth,
    ),
  ).toBe(true);
  await owner.getByRole("button", { name: "创建批次" }).click();
  const dialog = owner.getByRole("dialog");
  await expect(dialog).toBeInViewport();
  await expect(
    dialog.getByRole("button", { name: "保存草稿" }),
  ).toBeInViewport();
  await owner.screenshot({ path: join(out, "07-mobile-developer.png") });
  await dialog.getByRole("button", { name: "取消" }).click();
  expect(submissions).toBe(1);
  expect(errors).toEqual([]);
  writeFileSync(
    join(out, "workflow.json"),
    JSON.stringify(
      {
        app,
        batch,
        userId,
        claim,
        acceptedHTTP: 202,
        checkpoints,
        submissions,
        personalCodes: 1,
        qualifications: 1,
        ownerCounters: [1, 0, 1],
        errors,
      },
      null,
      2,
    ),
  );
  await user.context().close();
});
