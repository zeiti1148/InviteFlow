# 即邀 InviteFlow · 邀请码发放与资格激活平台

即邀面向应用限量内测。开发者可以分批开放名额，设置领取时间和邀请码有效期。用户领取个人邀请码后，可在工作台查询发码进度并激活内测资格。邀请码到期仍未激活，系统会自动回收名额。

**后端** · Java、Spring Boot、MyBatis-Plus、MySQL、Redis、Lua、RocketMQ、Caffeine

**前端** · React、TypeScript、Vite、Playwright

## 两个并发场景

**只剩一个名额，多人同时领取会怎样？** Redis 在同一次 Lua 脚本执行中校验领取时间、用户占位和剩余名额，完成预占并记录待发码任务。同一用户在同一批次重复提交会拿到原领取编号，已经占用名额的用户不能再从同一应用的其他批次领取。

**用户点击激活时，回收任务也在执行会怎样？** 激活和回收都先锁定同一条领取记录，再按 MySQL 的当前时间和邀请码状态执行条件更新。只有未使用且尚未到期的码可以激活，只有未使用且已经到期的码可以回收。同一个名额不会既被激活又被回收。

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

## 实现与源码

| 模块 | 关键实现 | 源码入口 |
| --- | --- | --- |
| 领取与查询 | 提交领取后返回编号，用户可凭编号查询发码结果。 | [InviteController](src/main/java/com/hmdp/controller/InviteController.java) · [InviteService](src/main/java/com/hmdp/service/InviteService.java) |
| 名额预占 | 按批次扣减余量，按应用和用户记录占位。 | [invite-accept.lua](src/main/resources/invite-accept.lua) · [AsyncClaims](src/main/java/com/hmdp/service/AsyncClaims.java) |
| 异步发码 | RocketMQ 消费者在 MySQL 事务内写入领取记录、更新额度并生成邀请码。定时任务核对 Redis 预占记录和数据库状态，补投未完成的任务。 | [InviteMessaging](src/main/java/com/hmdp/service/InviteMessaging.java) · [ReservationRecovery](src/main/java/com/hmdp/service/ReservationRecovery.java) |
| 激活与回收 | RocketMQ 延迟消息触发到期检查，定时扫描补查遗漏。两者复用同一套回收逻辑。 | [CodeLifecycleService](src/main/java/com/hmdp/service/CodeLifecycleService.java) · [表结构与迁移](src/main/resources/db) |
| 热点详情 | Caffeine 本地缓存减少 Redis 读取。Redis 缓存逻辑过期后异步刷新，短暂缓存不存在的记录，减少重复查库。 | [InviteDisplayCache](src/main/java/com/hmdp/service/InviteDisplayCache.java) |
| 缓存一致性 | 创建应用、创建批次或首次发布时，在同一事务中记录缓存失效事件。提交后立即尝试删除缓存，由 RocketMQ 补偿重试，缓存本身也设置过期时间。 | [InviteDisplayInvalidation](src/main/java/com/hmdp/service/InviteDisplayInvalidation.java) |
| 滑动窗口限流 | 通过注解和 Spring AOP 接入 Redis Lua，按接口或批次设置总额度，同时限制单个用户和 IP 的请求频率。 | [ClaimLimitAspect](src/main/java/com/hmdp/limiter/ClaimLimitAspect.java) · [claim-limit.lua](src/main/resources/claim-limit.lua) |
| 工作台 | 开发者管理应用和批次，用户浏览批次、找回领取记录并激活资格。 | [workspace.tsx](frontend/src/workspace.tsx) · [developer.tsx](frontend/src/developer.tsx) |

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
