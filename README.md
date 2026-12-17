# 即邀 · 邀请码发放平台

开发者可以按批次发布有限名额，用户可以领取个人邀请码、查询发放进度并激活资格。未激活的邀请码到期后会释放名额。同一用户重复领取同一批次时沿用原领取编号，已在一个应用中占位的用户无法通过其他批次重复占位。

**后端** · Java、Spring Boot、MyBatis-Plus、MySQL、Redis Lua、RocketMQ、Caffeine  
**前端** · React、TypeScript、Vite、Playwright

## 从领取到激活

```mermaid
sequenceDiagram
    participant Web as React 工作台
    participant API as Spring Boot
    participant R as Redis
    participant MQ as RocketMQ
    participant C as 发码消费者
    participant DB as MySQL
    Web->>API: 提交领取请求
    API->>R: Lua 校验窗口、占位及额度，记录待处理任务
    R-->>API: 返回领取编号
    API->>MQ: 尝试投递 CLAIM_RESERVED
    API-->>Web: 202 PENDING 和领取编号
    MQ->>C: 投递预占任务
    C->>R: 核对原始预占记录
    C->>DB: 在事务中写入领取、占位、额度和个人码
    Web->>API: 按领取编号查询
    API-->>Web: 发码完成后返回 ISSUED 和个人码
    Web->>API: 激活个人码
    API->>DB: 写入资格，更新占位和批次计数
```

**为什么领取接口返回 202？** 用户收到回执时，Redis 已经预留名额，消费者可能还没有完成发码。若消息发送超时，服务会保留预占记录，默认每 5 秒核对等待超过 30 秒的任务，按原编号补投。消费端核对任务并按领取编号幂等处理。

| 关注点 | 源码入口 |
| --- | --- |
| 领取和查询接口 | [InviteController](src/main/java/com/hmdp/controller/InviteController.java) · [InviteService](src/main/java/com/hmdp/service/InviteService.java) |
| 原子预占、幂等消费 | [invite-accept.lua](src/main/resources/invite-accept.lua) · [AsyncClaims](src/main/java/com/hmdp/service/AsyncClaims.java) |
| 消息补投、预占恢复 | [InviteMessaging](src/main/java/com/hmdp/service/InviteMessaging.java) · [ReservationRecovery](src/main/java/com/hmdp/service/ReservationRecovery.java) |
| 激活、到期回收 | [CodeLifecycleService](src/main/java/com/hmdp/service/CodeLifecycleService.java) · [表结构与迁移](src/main/resources/db) |
| 展示缓存、滑动窗口限流 | [InviteDisplayCache](src/main/java/com/hmdp/service/InviteDisplayCache.java) · [claim-limit.lua](src/main/resources/claim-limit.lua) |
| 用户工作台、开发者管理 | [workspace.tsx](frontend/src/workspace.tsx) · [developer.tsx](frontend/src/developer.tsx) |

## 本地运行

使用 macOS 或 Linux、JDK 17、Maven、Node.js 22.12+ 或 24、npm、Python 3、OpenSSL 和 Docker Compose v2。先启动本机 Docker。RocketMQ 镜像使用 linux/amd64，ARM 主机需要相应的模拟支持。

在项目根目录启动 [MySQL、Redis 和 RocketMQ](infra/web-demo/compose.yaml)，再启动后端。

```sh
sh scripts/web-demo.sh infra
mvn package
sh scripts/web-demo.sh start
```

在另一个终端从项目根目录启动前端。

```sh
cd frontend
npm ci
npm run dev
```

打开 [本地工作台](http://127.0.0.1:5178)。Vite 将 /user 和 /api 请求转发至本机 8082 端口。演示环境使用本地验证码，不会发送短信。输入测试号码 `13800138000`，点击「获取验证码」，在项目根目录运行以下命令，取回两分钟内有效的验证码。

```sh
sh scripts/web-demo.sh code 13800138000
```

首次启动会在 `.local/web-demo/runtime.env` 随机生成数据库口令和邀请码加密密钥。该文件仅保存在本机。保留已有数据卷时也要保留对应的密钥，否则已有邀请码无法解密。

## 验证一个名额的完整流程

1. 登录「开发者管理」，创建一个应用和一个当前开放、总额为 1 的批次，发布该批次。
2. 在无痕窗口用另一个测试号码登录，将上面命令中的号码一并替换。在「领取大厅」找到该批次，领取并查看发放结果。
3. 刷新页面，从「我的邀请码」找回记录。激活个人码后回到开发者窗口刷新，确认批次的总额、预留、激活计数依次为 1、0、1。

也可以在后端启动后运行 `python3 scripts/seed-web-demo.py`，创建包含未开始、开放中和已结束批次的演示数据。

结束演示时，先在前后端终端分别按 Ctrl+C，再从项目根目录执行 `sh scripts/web-demo.sh stop`。

## 构建与测试

- 后端执行 `mvn package`。两组 [Java 集成测试](src/test/java/com/hmdp/service) 需要专用环境，未启用 `INVITE_DISPLAY_IT` 时默认跳过。
- 前端安装依赖后，在 `frontend/` 执行 `npm run build`，进行类型检查并生成静态资源。
- 已启动演示中间件、完成前后端依赖安装和后端打包且本机装有 Google Chrome 时，从根目录运行 `python3 scripts/test-web.py`。脚本为 [浏览器测试](frontend/tests/workspace.spec.ts) 创建独立的数据库、Redis 容器和 MQ Topic。

## 运行边界

演示栈使用单实例 Redis 和单 Broker。Redis 开启 AOF 并禁止淘汰业务键。尚未落库的预占任务依赖 Redis，丢失全部 Redis 数据后无法仅靠 MySQL 重建这些任务。预占记录目前长期保留，恢复过程包含全量扫描。演示登录仅适合本机使用。

项目基于黑马点评教学工程演进，保留了原有的 Java 包名、Maven 构件名和部分用户会话代码。
