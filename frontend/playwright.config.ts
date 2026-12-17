import { defineConfig } from "@playwright/test";
if (
  !process.env.WEB_IT_URL ||
  !process.env.WEB_IT_REDIS?.startsWith("invite-web-it-") ||
  !/^invite_web_it_[a-f0-9]+$/.test(process.env.WEB_IT_DB || "")
) {
  throw new Error(
    "请从项目根目录运行 python3 scripts/test-web.py，使用独立的测试环境",
  );
}
export default defineConfig({
  testDir: "tests",
  workers: 1,
  timeout: 120000,
  reporter: "list",
  outputDir: process.env.WEB_IT_OUTPUT + "/browser-results",
  expect: { timeout: 12000 },
  use: {
    baseURL: process.env.WEB_IT_URL,
    channel: "chrome",
    viewport: { width: 1440, height: 950 },
    trace: "off",
    screenshot: "only-on-failure",
  },
});
