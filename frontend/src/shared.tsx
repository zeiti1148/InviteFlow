import { useCallback, useEffect, useState, type ReactNode } from "react";
import {
  AlertCircle,
  Inbox,
  RefreshCw,
  Ticket,
  Fingerprint,
} from "lucide-react";
import { errorText, type CatalogRow } from "./api";

export function useLoad<T>(load: () => Promise<T>, deps: React.DependencyList) {
  const [version, setVersion] = useState(0);
  const [state, setState] = useState<{
    data?: T;
    error?: string;
    loading: boolean;
  }>({ loading: true });
  useEffect(() => {
    let active = true;
    setState({ loading: true });
    load().then(
      (data) => active && setState({ data, loading: false }),
      (e) => active && setState({ error: errorText(e), loading: false }),
    );
    return () => {
      active = false;
    };
  }, [...deps, version]);
  return { ...state, refresh: useCallback(() => setVersion((v) => v + 1), []) };
}
export function useClock(clock = Date.now) {
  const [now, setNow] = useState(clock);
  useEffect(() => {
    const id = setInterval(() => setNow(clock()), 1000);
    return () => clearInterval(id);
  }, [clock]);
  return now;
}
export function date(value: number | string) {
  return new Intl.DateTimeFormat("zh-CN", {
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    hour12: false,
  }).format(new Date(value));
}
export function stage(b: CatalogRow, now: number) {
  if (now < b.opensMs) return "未开始";
  if (now >= b.closesMs) return "已结束";
  if (b.remaining === null) return "待预热";
  return b.remaining <= 0 ? "名额已满" : "进行中";
}
export function label(status: string, codeStatus?: string) {
  return (
    (
      {
        ACTIVATED: "已激活",
        UNUSED: "待激活",
        EXPIRED: "已过期",
        ISSUED: "已发码",
        PENDING: "处理中",
        RETRYABLE: "等待重试",
        TERMINATED: "已终止",
      } as Record<string, string>
    )[codeStatus || status] || status
  );
}
export function Badge({ children }: { children: string }) {
  const tone = ["进行中", "已激活", "已发布", "已发码"].includes(children)
    ? "green"
    : ["处理中", "待激活", "等待重试", "待预热"].includes(children)
      ? "amber"
      : ["未开始", "草稿"].includes(children)
        ? "blue"
        : "gray";
  return (
    <span className={"badge " + tone}>
      <i />
      {children}
    </span>
  );
}
export function Notice({
  children,
  retry,
}: {
  children: ReactNode;
  retry?: () => void;
}) {
  return (
    <div className="notice" role="alert">
      <AlertCircle size={17} />
      <span>{children}</span>
      {retry && <button onClick={retry}>重试</button>}
    </div>
  );
}
export function Empty({ children }: { children: ReactNode }) {
  return (
    <div className="empty">
      <Inbox size={28} />
      <div>{children}</div>
    </div>
  );
}
export function Busy() {
  return (
    <div className="busy" role="status">
      <RefreshCw size={18} />
      正在读取…
    </div>
  );
}
export function Pager({
  page,
  total,
  set,
}: {
  page: number;
  total: number;
  set: (n: number) => void;
}) {
  return (
    <footer className="pager">
      <span>共 {total} 条</span>
      <button disabled={page === 1} onClick={() => set(page - 1)}>
        上一页
      </button>
      <span>
        {page} / {Math.max(1, Math.ceil(total / 12))}
      </span>
      <button disabled={page * 12 >= total} onClick={() => set(page + 1)}>
        下一页
      </button>
    </footer>
  );
}
export function Brand() {
  return (
    <div className="brand">
      <span>
        <Ticket size={23} />
      </span>
      <b>即邀</b>
      <em>JIYAO</em>
    </div>
  );
}
export function TicketArt() {
  return (
    <div className="ticket-art" aria-hidden="true">
      <div className="ticket-shadow" />
      <div className="print-ticket">
        <div className="ticket-main">
          <div className="printed-top">
            <Ticket size={17} /> JIYAO STUDIO
          </div>
          <strong>Invite Pass</strong>
          <div className="print-rule" />
          <small>邀请码 · 资格凭证</small>
        </div>
        <div className="stub">
          <Fingerprint size={29} />
          <div className="barcode" />
        </div>
      </div>
    </div>
  );
}
export function Title({
  title,
  sub,
  action,
}: {
  title: string;
  sub: string;
  action?: ReactNode;
}) {
  return (
    <header className="title">
      <div>
        <h1>{title}</h1>
        <p>{sub}</p>
      </div>
      {action}
    </header>
  );
}
