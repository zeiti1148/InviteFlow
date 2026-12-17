import { useEffect, useRef, useState, type FormEvent } from "react";
import {
  Archive,
  Box,
  Braces,
  Check,
  Clock3,
  Database,
  GitBranch,
  Layers3,
  LockKeyhole,
  Plus,
  Radio,
  RefreshCw,
  ShieldCheck,
  Ticket,
  X,
} from "lucide-react";
import { Link } from "react-router-dom";
import { errorText, request, serverNow, type ID } from "./api";
import { Badge, Busy, Empty, Notice, Title, useClock, useLoad } from "./shared";

type AppRow = { id: ID; name: string };
type OwnerBatch = {
  id: ID;
  name: string;
  status: string;
  total: number;
  reserved: number;
  activated: number;
  opens_at: string;
  closes_at: string;
  activation_seconds: number;
};
function localInput(time: number) {
  const d = new Date(time);
  return new Date(time - d.getTimezoneOffset() * 60000)
    .toISOString()
    .slice(0, 16);
}
function CreateDialog({
  appId,
  close,
  saved,
}: {
  appId?: ID;
  close: () => void;
  saved: (id: ID) => void;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  const [busy, setBusy] = useState(false),
    [error, setError] = useState("");
  useEffect(() => {
    const d = dialog.current!;
    d.showModal();
    return () => d.close();
  }, []);
  async function submit(e: FormEvent<HTMLFormElement>) {
    e.preventDefault();
    setError("");
    const form = new FormData(e.currentTarget),
      name = String(form.get("name")).trim();
    if (!name) {
      setError("请输入名称");
      return;
    }
    let body: object = { name };
    if (appId) {
      const start = new Date(String(form.get("opensAt"))),
        end = new Date(String(form.get("closesAt")));
      if (end <= start) {
        setError("结束时间须晚于开放时间");
        return;
      }
      // Demo MySQL and JVM both use UTC. Local inputs represent the user's wall clock.
      body = {
        name,
        total: Number(form.get("total")),
        activationSeconds: Number(form.get("seconds")),
        opensAt: start.toISOString().slice(0, 19),
        closesAt: end.toISOString().slice(0, 19),
      };
    }
    setBusy(true);
    try {
      const r = await request<{ id: ID }>(
        appId ? "/api/apps/" + appId + "/batches" : "/api/apps",
        body,
      );
      saved(r.data.id);
    } catch (e) {
      setError(errorText(e));
      setBusy(false);
    }
  }
  return (
    <dialog
      ref={dialog}
      aria-labelledby="dialog-title"
      onCancel={(e) => {
        e.preventDefault();
        if (!busy) close();
      }}
    >
      <div className="dialog-head">
        <h2 id="dialog-title">{appId ? "创建批次" : "创建应用"}</h2>
        <button aria-label="关闭" disabled={busy} onClick={close}>
          <X size={17} />
        </button>
      </div>
      <form onSubmit={submit} onInput={() => setError("")}>
        <label>
          {appId ? "批次名称" : "应用名称"}
          <input
            name="name"
            required
            maxLength={100}
            autoFocus
            placeholder={appId ? "例如：公开体验批次" : "例如：设计协作空间"}
          />
        </label>
        {appId && (
          <>
            <div className="form-grid">
              <label>
                发放名额
                <input
                  name="total"
                  type="number"
                  min="1"
                  max="2147483647"
                  defaultValue="10"
                  required
                />
              </label>
              <label>
                激活期限（秒）
                <input
                  type="number"
                  name="seconds"
                  min="1"
                  max="2147483647"
                  defaultValue="3600"
                  required
                />
              </label>
            </div>
            <label>
              开放时间（本地）
              <input
                type="datetime-local"
                name="opensAt"
                defaultValue={localInput(Date.now() - 60000)}
                required
              />
            </label>
            <label>
              结束时间（本地）
              <input
                type="datetime-local"
                name="closesAt"
                defaultValue={localInput(Date.now() + 86400000)}
                required
              />
            </label>
          </>
        )}
        {error && <Notice>{error}</Notice>}
        <div className="actions">
          <button type="button" onClick={close} disabled={busy}>
            取消
          </button>
          <button className="primary" disabled={busy}>
            {busy ? "保存中…" : appId ? "保存草稿" : "保存应用"}
          </button>
        </div>
      </form>
    </dialog>
  );
}
function parseDatabaseDate(s: string) {
  const normalized = s.replace(" ", "T");
  return new Date(
    /Z|[+-]\d\d:\d\d$/.test(normalized) ? normalized : normalized + "Z",
  );
}
function databaseDate(s: string) {
  return parseDatabaseDate(s).toLocaleString("zh-CN", {
    month: "numeric",
    day: "numeric",
    hour: "2-digit",
    minute: "2-digit",
  });
}
function BatchStatus({ batch }: { batch: OwnerBatch }) {
  const now = useClock(serverNow);
  if (batch.status === "DRAFT") return <Badge>草稿</Badge>;
  const ended = now >= parseDatabaseDate(batch.closes_at).getTime();
  return <Badge>{ended ? "已结束" : "已发布"}</Badge>;
}

export function Developer() {
  const apps = useLoad(
    async () => (await request<AppRow[]>("/api/apps/mine")).data,
    [],
  );
  const [selection, setSelection] = useState(""),
    [dialog, setDialog] = useState(""),
    [error, setError] = useState(""),
    [feedback, setFeedback] = useState("");
  const [publishing, setPublishing] = useState<ID>();
  const selected =
    apps.data?.find((a) => String(a.id) === selection) || apps.data?.[0];
  const batches = useLoad(
    async () =>
      selected
        ? (await request<OwnerBatch[]>("/api/apps/" + selected.id + "/batches"))
            .data
        : [],
    [selected?.id],
  );
  async function publish(id: ID) {
    if (!selected) return;
    setPublishing(id);
    setError("");
    setFeedback("");
    try {
      await request(
        "/api/apps/" + selected.id + "/batches/" + id + "/publish",
        null,
      );
      setFeedback("批次已发布，可在领取大厅查看");
      batches.refresh();
    } catch (e) {
      setError(errorText(e));
    } finally {
      setPublishing(undefined);
    }
  }
  return (
    <>
      <Title
        title="开发者管理"
        sub="管理自己创建的应用、发放批次和名额。"
        action={
          <button className="primary" onClick={() => setDialog("app")}>
            <Plus size={16} />
            创建应用
          </button>
        }
      />
      {error && <Notice>{error}</Notice>}
      {feedback && (
        <p className="accepted" role="status">
          <Check size={16} />
          {feedback}
        </p>
      )}
      {apps.loading ? (
        <Busy />
      ) : apps.error ? (
        <Notice retry={apps.refresh}>{apps.error}</Notice>
      ) : !selected ? (
        <section className="panel">
          <Empty>还没有应用，创建第一个应用即可配置发放批次。</Empty>
        </section>
      ) : (
        <>
          <section className="panel app-select">
            <span className="app-icon">
              <Box />
            </span>
            <label>
              当前管理应用
              <select
                value={selected.id}
                onChange={(e) => {
                  setSelection(e.target.value);
                  setFeedback("");
                  setError("");
                }}
              >
                {apps.data?.map((a) => (
                  <option value={a.id} key={a.id}>
                    {a.name}
                  </option>
                ))}
              </select>
            </label>
            <span className="meta">应用 ID · {selected.id}</span>
          </section>
          <section className="panel">
            <div className="panel-head split">
              <h2>
                <Layers3 />
                发放批次
              </h2>
              <div className="actions">
                <button disabled={batches.loading} onClick={batches.refresh}>
                  <RefreshCw size={16} />
                  刷新批次
                </button>
                <button onClick={() => setDialog("batch")}>
                  <Plus size={16} />
                  创建批次
                </button>
              </div>
            </div>
            {batches.loading ? (
              <Busy />
            ) : batches.error ? (
              <Notice retry={batches.refresh}>{batches.error}</Notice>
            ) : !batches.data?.length ? (
              <Empty>该应用尚无批次。创建草稿并发布后即可领取。</Empty>
            ) : (
              <div className="table-wrap">
                <table>
                  <thead>
                    <tr>
                      <th>批次 / 激活期限</th>
                      <th>批次状态</th>
                      <th>总额 / 预留 / 激活</th>
                      <th>领取窗口 · 本地</th>
                      <th>操作</th>
                    </tr>
                  </thead>
                  <tbody>
                    {batches.data.map((b) => (
                      <tr key={b.id}>
                        <td>
                          <b>{b.name}</b>
                          <small>{b.activation_seconds} 秒</small>
                        </td>
                        <td>
                          <BatchStatus batch={b} />
                        </td>
                        <td>
                          {b.total} / {b.reserved} / {b.activated}
                        </td>
                        <td>
                          {databaseDate(b.opens_at)}
                          <small>至 {databaseDate(b.closes_at)}</small>
                        </td>
                        <td>
                          {b.status === "DRAFT" ? (
                            <button
                              disabled={publishing !== undefined}
                              onClick={() => publish(b.id)}
                            >
                              {publishing === b.id ? "发布中…" : "发布"}
                            </button>
                          ) : (
                            <Link to={"/batch/" + b.id}>查看批次</Link>
                          )}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
          </section>
        </>
      )}
      {dialog && (
        <CreateDialog
          appId={dialog === "batch" ? selected?.id : undefined}
          close={() => setDialog("")}
          saved={(id) => {
            if (dialog === "app") {
              setSelection(String(id));
              apps.refresh();
              setFeedback("应用已创建");
            } else {
              batches.refresh();
              setFeedback("批次草稿已保存");
            }
            setDialog("");
          }}
        />
      )}
    </>
  );
}

const nodes = [
  {
    icon: ShieldCheck,
    tag: "HTTP",
    name: "领取入口",
    body: "验证 Redis 登录会话，按批次、用户与 IP 执行滑动窗口限流。",
  },
  {
    icon: Braces,
    tag: "REDIS LUA",
    name: "原子预占",
    body: "校验发布状态、时间、库存和应用占位，原子扣减名额并记录任务。",
  },
  {
    icon: Radio,
    tag: "ROCKETMQ",
    name: "异步投递",
    body: "发送 CLAIM_RESERVED。请求返回 202 和领取编号，前端按编号查询。",
  },
  {
    icon: Database,
    tag: "MYSQL",
    name: "事务发码",
    body: "消费者核验原始预占，在事务中幂等写入领取、占位、额度和个人码。",
  },
];
export function Architecture() {
  return (
    <>
      <Title
        title="技术架构"
        sub="从一次领取请求，追踪名额、邀请码与应用资格的状态变化。"
      />
      <section className="panel padded">
        <h2>
          <GitBranch />
          领取与发码链路
        </h2>
        <div className="flow">
          {nodes.map((n) => (
            <article key={n.tag}>
              <span className="flow-icon">
                <n.icon />
              </span>
              <small>{n.tag}</small>
              <h3>{n.name}</h3>
              <p>{n.body}</p>
            </article>
          ))}
        </div>
      </section>
      <div className="arch-grid">
        {[
          {
            icon: Ticket,
            title: "资格激活",
            body: "校验用户、应用和码摘要。在同一事务内把预留名额转为已激活资格，重复激活返回原资格。",
          },
          {
            icon: Clock3,
            title: "回收与补偿",
            body: "延时消息与定时扫描共用到期回收逻辑。对账任务重投滞留预占，恢复任务合并 MySQL 状态与尚未落库的 Redis 任务。",
          },
          {
            icon: Archive,
            title: "详情缓存",
            body: "应用与批次展示详情通过 Caffeine 和 Redis 两级缓存读取。发布事务记录失效事件，提交后清理缓存，Outbox 补偿失败的失效通知。",
          },
          {
            icon: LockKeyhole,
            title: "幂等与互斥",
            body: "同批次读取历史领取编号。同一用户在同一应用跨批次共享占位，MySQL 约束和事务锁保护消费与资格变更。",
          },
        ].map((n) => (
          <section key={n.title} className="panel padded">
            <h2>
              <n.icon />
              {n.title}
            </h2>
            <p>{n.body}</p>
          </section>
        ))}
      </div>
    </>
  );
}
