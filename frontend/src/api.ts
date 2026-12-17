import { parse } from "lossless-json";

let serverOffsetMs = 0;
export const serverNow = () => Date.now() + serverOffsetMs;

export const sessionKey = "jiyao.session";
export type ID = number | string;
export type User = { id: ID; nickName: string };
export type CatalogRow = {
  id: ID;
  appId: ID;
  name: string;
  appName: string;
  total: number;
  remaining: number | null;
  opensMs: number;
  closesMs: number;
  activationSeconds: number;
  myClaimId: string | null;
  occupied: boolean;
};
export type Claim = {
  claimId: ID;
  batchId?: ID;
  appId?: ID;
  expireMs?: number;
  status: string;
  message: string;
  codeStatus?: string;
  code?: string;
  expireAt?: string;
};
export type Receipt = {
  claimId: string;
  batchId: ID;
  appId: ID;
  appName: string;
  batchName: string;
};
export type HistoryRow = Receipt & {
  status: string;
  codeStatus?: string;
  expireMs?: number;
};
export type Envelope<T> = {
  success: boolean;
  data: T;
  total?: number;
  errorMsg?: string;
};
const reasons: Record<string, string> = {
  CLOSED: "当前不在领取时间窗口内",
  SOLD_OUT: "本批次名额已领完",
  OCCUPIED: "你已占用该应用的其他批次名额",
  RETRY: "名额正在同步，请稍后刷新",
};
export class ApiError extends Error {
  constructor(
    readonly status: number,
    message: string,
  ) {
    super(message);
  }
}
export function errorText(e: unknown) {
  return e instanceof Error ? e.message : "请求失败，请重试";
}
export async function request<T>(
  path: string,
  body?: object | null,
): Promise<Envelope<T>> {
  const token = localStorage.getItem(sessionKey);
  const publicPath = path.startsWith("/user/code?") || path === "/user/login";
  const controller = new AbortController();
  const timeout = window.setTimeout(() => controller.abort(), 15000);
  try {
    const response = await fetch(path, {
      method: body === undefined ? "GET" : "POST",
      signal: controller.signal,
      cache: "no-store",
      headers: {
        ...(token && !publicPath ? { authorization: token } : {}),
        ...(body ? { "Content-Type": "application/json" } : {}),
      },
      body: body ? JSON.stringify(body) : undefined,
    });
    const serverDate = Date.parse(response.headers.get("Date") || "");
    if (Number.isFinite(serverDate)) serverOffsetMs = serverDate - Date.now();
    if (response.status === 401) {
      if (token && localStorage.getItem(sessionKey) === token) {
        localStorage.removeItem(sessionKey);
        window.dispatchEvent(new Event("session-expired"));
      }
      throw new Error("登录已失效，请重新登录");
    }
    const raw = await response.text();
    let value: Envelope<T> | undefined;
    try {
      value = parse(raw, undefined, (text) => {
        const number = Number(text);
        return Number.isInteger(number) && !Number.isSafeInteger(number)
          ? text
          : number;
      }) as Envelope<T>;
    } catch {
      /* A proxy failure can return a non-JSON response. */
    }
    if (!response.ok || !value?.success) {
      const message = value?.errorMsg;
      throw new ApiError(
        response.status,
        message
          ? reasons[message] || message
          : response.status === 429
            ? "请求过于频繁，请稍后重试"
            : "服务暂不可用（HTTP " + response.status + "）",
      );
    }
    return value;
  } catch (error) {
    if (controller.signal.aborted)
      throw new Error("请求超时，请刷新查询处理结果");
    if (error instanceof TypeError)
      throw new Error("无法连接服务，请检查网络后重试");
    throw error;
  } finally {
    clearTimeout(timeout);
  }
}

function receiptKey(user: ID) {
  return "jiyao.pending." + user;
}
export function receipts(user: ID): Receipt[] {
  try {
    const rows = JSON.parse(localStorage.getItem(receiptKey(user)) || "[]");
    return Array.isArray(rows)
      ? rows.filter((r) => r && /^\d+$/.test(r.claimId))
      : [];
  } catch {
    return [];
  }
}
export function remember(user: ID, row: Receipt) {
  localStorage.setItem(
    receiptKey(user),
    JSON.stringify([
      row,
      ...receipts(user).filter((r) => r.claimId !== row.claimId),
    ]),
  );
}
export function forget(user: ID, id: string) {
  localStorage.setItem(
    receiptKey(user),
    JSON.stringify(receipts(user).filter((r) => r.claimId !== id)),
  );
}
