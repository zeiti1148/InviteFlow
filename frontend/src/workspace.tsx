import { useEffect, useState } from "react";
import { Link, useNavigate, useParams, useLocation } from "react-router-dom";
import {
  Box,
  CalendarDays,
  Check,
  CircleCheck,
  Clock3,
  Copy,
  KeyRound,
  Layers3,
  RefreshCw,
  Search,
  Ticket,
  Users,
} from "lucide-react";
import {
  ApiError,
  errorText,
  serverNow,
  forget,
  receipts,
  remember,
  request,
  type CatalogRow,
  type Claim,
  type HistoryRow,
  type ID,
  type User,
} from "./api";
import {
  Badge,
  Busy,
  date,
  Empty,
  label,
  Notice,
  Pager,
  stage,
  TicketArt,
  Title,
  useClock,
  useLoad,
} from "./shared";

function Metric({
  icon: Icon,
  title,
  value,
}: {
  icon: typeof Ticket;
  title: string;
  value: React.ReactNode;
}) {
  return (
    <div className="metric">
      <span className="metric-icon">
        <Icon size={18} />
      </span>
      <div>
        <small>{title}</small>
        <strong>{value}</strong>
      </div>
    </div>
  );
}
export function Catalog() {
  const [page, setPage] = useState(1);
  const [input, setInput] = useState(""),
    [search, setSearch] = useState("");
  const query = useLoad(
    () =>
      request<CatalogRow[]>(
        "/api/catalog?page=" + page + "&search=" + encodeURIComponent(search),
      ),
    [page, search],
  );
  const now = useClock(serverNow);
  return (
    <>
      <div className="hero">
        <div>
          <div className="hero-icon">
            <Ticket size={16} /> 邀请码工作台
          </div>
          <h1>领取大厅</h1>
          <p>浏览已发布批次，领取你的专属应用资格。</p>
        </div>
        <TicketArt />
      </div>
      <div className="section-head">
        <div>
          <h2>
            <Layers3 />
            已发布批次
          </h2>
          <p>查看开放时间与可领取名额</p>
        </div>
        <button
          className="secondary"
          onClick={query.refresh}
          disabled={query.loading}
        >
          <RefreshCw size={15} />
          刷新
        </button>
      </div>
      <section className="panel">
        <div className="toolbar">
          <form
            className="search"
            onSubmit={(e) => {
              e.preventDefault();
              setPage(1);
              setSearch(input.trim());
            }}
          >
            <Search size={17} />
            <input
              aria-label="搜索应用或批次"
              value={input}
              maxLength={100}
              placeholder="搜索应用或批次"
              onChange={(e) => setInput(e.target.value)}
            />
            <button>搜索</button>
          </form>
          {search && (
            <button
              onClick={() => {
                setInput("");
                setSearch("");
                setPage(1);
              }}
            >
              清除筛选
            </button>
          )}
        </div>
        {query.loading ? (
          <Busy />
        ) : query.error ? (
          <Notice retry={query.refresh}>{query.error}</Notice>
        ) : (
          query.data && (
            <>
              {query.data.data.length ? (
                <div className="table-wrap catalog-table">
                  <table>
                    <thead>
                      <tr>
                        <th>应用 / 批次</th>
                        <th>领取状态</th>
                        <th>剩余 / 总名额</th>
                        <th>开放时间 · 本地</th>
                        <th>操作</th>
                      </tr>
                    </thead>
                    <tbody>
                      {query.data.data.map((b) => (
                        <tr key={b.id}>
                          <td>
                            <div className="table-name">
                              <span className="app-icon">
                                <Box size={20} />
                              </span>
                              <div>
                                <b>{b.appName}</b>
                                <small>{b.name}</small>
                              </div>
                            </div>
                          </td>
                          <td>
                            <Badge>{stage(b, now)}</Badge>
                          </td>
                          <td>
                            <strong className="number">
                              {b.remaining ?? "—"}
                            </strong>{" "}
                            / {b.total}
                          </td>
                          <td className="time">
                            {date(b.opensMs)}
                            <small>至 {date(b.closesMs)}</small>
                          </td>
                          <td>
                            <div className="actions">
                              <Link to={"/batch/" + b.id}>查看批次</Link>
                              {b.myClaimId && (
                                <Link to={"/claims/" + b.myClaimId}>
                                  查看领取结果
                                </Link>
                              )}
                            </div>
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              ) : (
                <Empty>
                  {search ? "没有匹配的批次" : "暂无已发布批次"}
                  <p>
                    {!search && (
                      <Link to="/developer">前往开发者管理创建并发布批次</Link>
                    )}
                  </p>
                </Empty>
              )}
              <Pager total={query.data.total || 0} page={page} set={setPage} />
            </>
          )
        )}
      </section>
    </>
  );
}

export function Batch({ user }: { user: User }) {
  const { id } = useParams();
  const q = useLoad(
    async () =>
      (
        await request<CatalogRow[]>(
          "/api/catalog?batchId=" + encodeURIComponent(id!),
        )
      ).data[0] || null,
    [id],
  );
  const now = useClock(serverNow),
    navigate = useNavigate();
  const [busy, setBusy] = useState(false),
    [error, setError] = useState("");
  const [details, setDetails] = useState(""),
    [detailBusy, setDetailBusy] = useState(false);
  const b = q.data;
  async function accept(batch: CatalogRow) {
    setError("");
    setBusy(true);
    try {
      const c = (
        await request<Claim>("/api/batches/" + batch.id + "/claims", null)
      ).data;
      remember(user.id, {
        claimId: String(c.claimId),
        appId: batch.appId,
        batchId: batch.id,
        appName: batch.appName,
        batchName: batch.name,
      });
      navigate("/claims/" + c.claimId, { state: { accepted: c.message } });
    } catch (e) {
      setError(errorText(e));
      q.refresh();
    } finally {
      setBusy(false);
    }
  }
  async function detail(batch: CatalogRow) {
    setDetailBusy(true);
    setDetails("");
    setError("");
    try {
      const [a, b] = await Promise.all([
        request<{ name: string }>("/api/apps/" + batch.appId),
        request<{ name: string; activationSeconds: number }>(
          "/api/batches/" + batch.id,
        ),
      ]);
      setDetails(
        a.data.name +
          " / " +
          b.data.name +
          " · 发码后 " +
          b.data.activationSeconds +
          " 秒内激活",
      );
    } catch (e) {
      setError(errorText(e));
    } finally {
      setDetailBusy(false);
    }
  }
  const phase = b && stage(b, now);
  return (
    <>
      <Link className="back" to="/catalog">
        返回领取大厅
      </Link>
      {error && <Notice>{error}</Notice>}
      {q.loading ? (
        <Busy />
      ) : q.error ? (
        <Notice retry={q.refresh}>{q.error}</Notice>
      ) : !b ? (
        <Empty>批次不存在或尚未发布</Empty>
      ) : (
        <>
          <Title
            title={b.name}
            sub={b.appName + " · 批次 #" + b.id}
            action={<Badge>{phase!}</Badge>}
          />
          <div className="metrics">
            <Metric
              icon={Users}
              title="剩余名额"
              value={b.remaining ?? "待预热"}
            />
            <Metric icon={Ticket} title="批次总名额" value={b.total} />
            <Metric
              icon={Clock3}
              title="激活期限"
              value={b.activationSeconds + " 秒"}
            />
          </div>
          <section className="panel padded">
            <h2>
              <CalendarDays />
              领取窗口
            </h2>
            <p>
              {date(b.opensMs)} 至 {date(b.closesMs)}（本地时间）
            </p>
            <div className="actions">
              {b.myClaimId ? (
                <Link className="primary" to={"/claims/" + b.myClaimId}>
                  查看已领取记录
                </Link>
              ) : (
                <button
                  className="primary"
                  onClick={() => accept(b)}
                  disabled={busy || phase !== "进行中" || b.occupied}
                >
                  {busy
                    ? "正在提交…"
                    : b.occupied
                      ? "已占用该应用名额"
                      : phase === "进行中"
                        ? "领取邀请码"
                        : phase}
                </button>
              )}
              <button onClick={q.refresh}>
                <RefreshCw size={16} />
                刷新名额
              </button>
            </div>
          </section>
          <section className="panel padded">
            <h2>
              <Box />
              应用与批次详情
            </h2>
            <p>读取服务端展示详情，核对批次配置。</p>
            <button disabled={detailBusy} onClick={() => detail(b)}>
              {detailBusy ? "读取中…" : "读取展示详情"}
            </button>
            {details && <p role="status">{details}</p>}
          </section>
        </>
      )}
    </>
  );
}

export function Wallet({ user }: { user: User }) {
  const [page, setPage] = useState(1);
  const q = useLoad(
    () => request<HistoryRow[]>("/api/me/claims?page=" + page),
    [page, user.id],
  );
  const qual = useLoad(
    () =>
      request<{ id: ID; claim_id: ID; app_id: ID }[]>("/api/me/qualifications"),
    [user.id],
  );
  // A fresh demo database may reuse a numerical user ID. Only display local
  // receipts after the current session can read the corresponding server record.
  const verified = useLoad(async () => {
    const valid = [];
    for (const receipt of receipts(user.id)) {
      try {
        const result = await request<Claim>("/api/claims/" + receipt.claimId);
        if (String(result.data.batchId) === String(receipt.batchId))
          valid.push(receipt);
      } catch (e) {
        if (!(e instanceof ApiError && e.status === 404)) throw e;
        forget(user.id, receipt.claimId);
      }
    }
    return valid;
  }, [user.id]);
  const pending = (verified.data || []).filter(
    (r) => !q.data?.data.some((c) => String(c.claimId) === r.claimId),
  );
  return (
    <>
      <Title
        title="我的邀请码"
        sub="查看领取记录、邀请码及应用资格。"
        action={
          <button
            onClick={() => {
              q.refresh();
              qual.refresh();
              verified.refresh();
            }}
          >
            <RefreshCw size={16} />
            刷新
          </button>
        }
      />
      <div className="metrics">
        <Metric
          icon={Ticket}
          title="已落库领取记录"
          value={q.data?.total ?? "—"}
        />
        <Metric
          icon={CircleCheck}
          title="已激活资格"
          value={qual.data?.data.length ?? "—"}
        />
      </div>
      {verified.error && (
        <Notice retry={verified.refresh}>{verified.error}</Notice>
      )}
      {qual.error && <Notice retry={qual.refresh}>{qual.error}</Notice>}
      {page === 1 && !!pending.length && (
        <section className="panel padded">
          <h2>
            <Clock3 />
            本机受理回执
          </h2>
          {pending.map((r) => (
            <p key={r.claimId}>
              {r.appName} · {r.batchName}　
              <Link to={"/claims/" + r.claimId}>查询受理结果</Link>
            </p>
          ))}
        </section>
      )}
      <section className="panel">
        <div className="panel-head split">
          <h2>
            <Ticket />
            领取记录
          </h2>
          <Link to="/catalog">按批次找回领取</Link>
        </div>
        {q.loading ? (
          <Busy />
        ) : q.error ? (
          <Notice retry={q.refresh}>{q.error}</Notice>
        ) : (
          q.data && (
            <>
              {q.data.data.length ? (
                <div className="table-wrap">
                  <table>
                    <thead>
                      <tr>
                        <th>应用 / 批次</th>
                        <th>发码状态</th>
                        <th>邀请码状态</th>
                        <th>操作</th>
                      </tr>
                    </thead>
                    <tbody>
                      {q.data.data.map((r) => (
                        <tr key={r.claimId}>
                          <td>
                            <b>{r.appName}</b>
                            <small>{r.batchName}</small>
                          </td>
                          <td>
                            <Badge>{label(r.status)}</Badge>
                          </td>
                          <td>
                            {r.codeStatus ? (
                              <Badge>{label(r.status, r.codeStatus)}</Badge>
                            ) : (
                              "—"
                            )}
                          </td>
                          <td>
                            <Link to={"/claims/" + r.claimId}>查看邀请码</Link>
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              ) : (
                <Empty>
                  还没有已落库的领取记录
                  <p>
                    <Link to="/catalog">去领取大厅</Link>
                  </p>
                </Empty>
              )}
              <Pager total={q.data.total || 0} page={page} set={setPage} />
            </>
          )
        )}
      </section>
    </>
  );
}

export function ClaimResult({ user }: { user: User }) {
  const { id } = useParams();
  const location = useLocation();
  const [version, setVersion] = useState(0),
    [claim, setClaim] = useState<Claim>(),
    [error, setError] = useState(""),
    [busy, setBusy] = useState(false);
  const [feedback, setFeedback] = useState("");
  const now = useClock(serverNow);
  useEffect(() => {
    let alive = true,
      timer: ReturnType<typeof setTimeout>;
    async function poll() {
      try {
        const r = (await request<Claim>("/api/claims/" + id)).data;
        if (!alive) return;
        setClaim(r);
        setError("");
        if (r.status === "PENDING") timer = setTimeout(poll, 1600);
        else forget(user.id, id!);
      } catch (e) {
        if (alive) setError(errorText(e));
      }
    }
    poll();
    return () => {
      alive = false;
      clearTimeout(timer);
    };
  }, [id, user.id, version]);
  useEffect(() => {
    if (claim?.codeStatus !== "UNUSED" || !claim.expireMs || error) return;
    // The expiry check can commit a little after the deadline.
    const delay = Math.max(
      2000,
      Math.min(2147483647, claim.expireMs - serverNow() + 200),
    );
    const timer = setTimeout(() => setVersion((v) => v + 1), delay);
    return () => clearTimeout(timer);
  }, [claim, error]);
  async function activate() {
    if (!claim?.code || !claim.appId) return;
    setBusy(true);
    setFeedback("");
    setError("");
    try {
      await request("/api/codes/activate", {
        appId: String(claim.appId),
        code: claim.code,
      });
      setFeedback("资格已激活");
      setVersion((v) => v + 1);
    } catch (e) {
      setError(errorText(e));
    } finally {
      setBusy(false);
    }
  }
  const expired = claim?.expireMs != null && now >= claim.expireMs;
  return (
    <>
      <Link className="back" to="/wallet">
        返回我的邀请码
      </Link>
      <Title
        title="领取结果"
        sub={"领取编号 " + id}
        action={
          <button onClick={() => setVersion((v) => v + 1)}>
            <RefreshCw size={16} />
            重新查询
          </button>
        }
      />
      {location.state?.accepted && (
        <div className="accepted">
          <Check size={17} />
          受理回执 · {location.state.accepted}
        </div>
      )}
      {error && <Notice retry={() => setVersion((v) => v + 1)}>{error}</Notice>}
      {!claim && !error && <Busy />}
      {claim && (
        <section className="panel padded result">
          <div className="result-head">
            <span className="login-icon">
              <Ticket />
            </span>
            <div>
              <h2>{claim.message}</h2>
              <small>服务端领取状态 · {claim.status}</small>
            </div>
            <Badge>{label(claim.status, claim.codeStatus)}</Badge>
          </div>
          {claim.status === "PENDING" && (
            <p role="status">
              正在查询异步发码结果。离开后可在「我的邀请码」继续查看。
            </p>
          )}
          {claim.code && (
            <>
              <div className="code-card">
                <small>专属邀请码</small>
                <div>
                  <code>{claim.code}</code>
                  <button
                    aria-label="复制邀请码"
                    onClick={async () => {
                      try {
                        await navigator.clipboard.writeText(claim.code!);
                        setFeedback("已复制邀请码");
                      } catch {
                        setFeedback("请选中邀请码并复制");
                      }
                    }}
                  >
                    <Copy size={17} />
                  </button>
                </div>
              </div>
            </>
          )}
          {claim.expireMs && <p>激活截止时间　{date(claim.expireMs)}</p>}
          {claim.codeStatus === "UNUSED" && (
            <button
              className="primary"
              disabled={busy || expired || feedback === "资格已激活"}
              onClick={activate}
            >
              <KeyRound size={16} />
              {expired ? "已超过激活期限" : busy ? "激活中…" : "激活资格"}
            </button>
          )}
          {claim.codeStatus === "ACTIVATED" && (
            <div className="accepted">
              <CircleCheck size={17} />
              此邀请码已激活，可在我的邀请码查看资格。
            </div>
          )}
          {claim.codeStatus === "EXPIRED" && (
            <p>邀请码已过期，未激活名额已回收。</p>
          )}
          {feedback && <p role="status">{feedback}</p>}
        </section>
      )}
    </>
  );
}
