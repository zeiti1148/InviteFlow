import React, { useEffect, useState } from "react";
import { createRoot } from "react-dom/client";
import {
  BrowserRouter,
  Routes,
  Route,
  Navigate,
  NavLink,
  useLocation,
  useNavigate,
} from "react-router-dom";
import {
  LayoutGrid,
  Ticket,
  Layers3,
  Workflow,
  LogOut,
  ShieldCheck,
  Smartphone,
  KeyRound,
  PanelsTopLeft,
  Menu,
  X,
} from "lucide-react";
import { errorText, request, sessionKey, type User } from "./api";
import { Brand, Busy, Notice, TicketArt, useClock, useLoad } from "./shared";
import { Catalog, Batch, Wallet, ClaimResult } from "./workspace";
import { Developer, Architecture } from "./developer";
import "./style.css";

function Login({
  onLogin,
  expired,
}: {
  onLogin: (token: string) => void;
  expired: boolean;
}) {
  const [phone, setPhone] = useState("");
  const [code, setCode] = useState("");
  const [busy, setBusy] = useState("");
  const [error, setError] = useState("");
  const [sent, setSent] = useState("");
  const [until, setUntil] = useState(0);
  const now = useClock();
  async function send() {
    setError("");
    if (!/^1\d{10}$/.test(phone)) {
      setError("请输入 11 位手机号");
      return;
    }
    setBusy("send");
    try {
      await request("/user/code?phone=" + phone, null);
      setSent(phone);
      setUntil(Date.now() + 60000);
    } catch (e) {
      setError(errorText(e));
    } finally {
      setBusy("");
    }
  }
  async function login(event: React.FormEvent) {
    event.preventDefault();
    setBusy("login");
    setError("");
    try {
      const r = await request<string>("/user/login", { phone, code });
      onLogin(r.data);
    } catch (e) {
      setError(errorText(e));
    } finally {
      setBusy("");
    }
  }
  return (
    <main className="login-page">
      <section className="poster">
        <Brand />
        <div className="poster-content">
          <div className="poster-line" />
          <h1>
            邀请码发放
            <br />
            与资格激活
          </h1>
          <p>领取邀请码，激活应用的专属访问资格。</p>
        </div>
        <TicketArt />
        <footer>
          <Ticket size={17} /> 邀请码工作台
        </footer>
      </section>
      <section className="login-side">
        <div className="login-card">
          <div className="login-icon">
            <KeyRound />
          </div>
          <h2>登录即邀</h2>
          <p>使用手机号和验证码进入工作台。</p>
          {expired && <Notice>登录已失效，请重新登录</Notice>}
          <form onSubmit={login}>
            <label>
              手机号
              <div className="field-icon">
                <Smartphone size={18} />
                <input
                  type="tel"
                  autoComplete="tel"
                  required
                  pattern="1[0-9]{10}"
                  maxLength={11}
                  value={phone}
                  placeholder="请输入 11 位手机号"
                  onChange={(e) => setPhone(e.target.value)}
                />
              </div>
            </label>
            <label>
              验证码
              <div className="field-icon">
                <ShieldCheck size={18} />
                <input
                  inputMode="numeric"
                  autoComplete="one-time-code"
                  required
                  pattern="[0-9]{6}"
                  maxLength={6}
                  value={code}
                  placeholder="6 位验证码"
                  onChange={(e) => setCode(e.target.value)}
                />
                <button
                  className="inline"
                  disabled={!!busy || (sent === phone && now < until)}
                  type="button"
                  onClick={send}
                >
                  {sent === phone && now < until
                    ? Math.ceil((until - now) / 1000) + "s"
                    : "获取验证码"}
                </button>
              </div>
            </label>
            {sent === phone && sent && (
              <p className="hint" role="status">
                验证码已生成，有效期 2 分钟。请在项目根目录运行以下命令查看：
                <br />
                <code>sh scripts/web-demo.sh code {phone}</code>
              </p>
            )}
            {error && <Notice>{error}</Notice>}
            <button className="primary login-button" disabled={!!busy}>
              {busy === "login" ? "登录中…" : "登录工作台"}
            </button>
          </form>
          <p className="login-note">
            <ShieldCheck size={16} /> 首次登录将自动创建账号
          </p>
        </div>
      </section>
    </main>
  );
}

const navigation = [
  { path: "/catalog", title: "领取大厅", icon: LayoutGrid },
  { path: "/wallet", title: "我的邀请码", icon: Ticket },
  { path: "/developer", title: "开发者管理", icon: Layers3 },
  { path: "/architecture", title: "技术架构", icon: Workflow },
];
function Console({ user, logout }: { user: User; logout: () => void }) {
  const location = useLocation();
  const [menu, setMenu] = useState(false);
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  useEffect(() => {
    setMenu(false);
  }, [location.pathname]);
  const section = location.pathname.startsWith("/claims")
    ? "领取结果"
    : location.pathname.startsWith("/batch")
      ? "批次详情"
      : navigation.find((n) => location.pathname.startsWith(n.path))?.title ||
        "工作台";
  async function signout() {
    setBusy(true);
    try {
      await request("/user/logout", null);
      logout();
    } catch (e) {
      setError(errorText(e));
    } finally {
      setBusy(false);
    }
  }
  return (
    <div className="shell">
      {menu && (
        <button
          aria-label="关闭导航"
          className="scrim"
          onClick={() => setMenu(false)}
        />
      )}
      <aside className={menu ? "sidebar open" : "sidebar"}>
        <Brand />
        <div className="side-label">工作空间</div>
        <nav>
          {navigation.map((n) => (
            <NavLink
              key={n.path}
              to={n.path}
              className={({ isActive }) =>
                isActive ||
                (n.path === "/wallet" && section === "领取结果") ||
                (n.path === "/catalog" && section === "批次详情")
                  ? "active"
                  : ""
              }
            >
              <n.icon size={19} />
              {n.title}
            </NavLink>
          ))}
        </nav>
        <div className="profile">
          <span className="avatar">
            {user.nickName.slice(0, 1).toUpperCase()}
          </span>
          <div>
            <b>{user.nickName}</b>
            <small>个人工作空间</small>
          </div>
          <button
            title="退出登录"
            aria-label="退出登录"
            disabled={busy}
            onClick={signout}
          >
            <LogOut size={18} />
          </button>
        </div>
      </aside>
      <section className="content">
        <div className="topbar">
          <button
            className="mobile-menu"
            aria-label="展开导航"
            onClick={() => setMenu((v) => !v)}
          >
            {menu ? <X /> : <Menu />}
          </button>
          <PanelsTopLeft size={16} /> 工作台 <span>/</span>
          <strong>{section}</strong>
        </div>
        <main className="page" key={user.id}>
          {error && <Notice>{error}</Notice>}
          <Routes key={location.pathname}>
            <Route path="/catalog" element={<Catalog />} />
            <Route path="/batch/:id" element={<Batch user={user} />} />
            <Route path="/wallet" element={<Wallet user={user} />} />
            <Route path="/claims/:id" element={<ClaimResult user={user} />} />
            <Route path="/developer" element={<Developer />} />
            <Route path="/architecture" element={<Architecture />} />
            <Route path="*" element={<Navigate to="/catalog" replace />} />
          </Routes>
        </main>
      </section>
    </div>
  );
}
function App() {
  const [token, setToken] = useState(() => localStorage.getItem(sessionKey));
  const [expired, setExpired] = useState(false);
  const navigate = useNavigate();
  useEffect(() => {
    const expire = () => {
      setToken(null);
      setExpired(true);
    };
    const sync = (e: StorageEvent) => {
      if (e.key === sessionKey) setToken(e.newValue);
    };
    window.addEventListener("session-expired", expire);
    window.addEventListener("storage", sync);
    return () => {
      window.removeEventListener("session-expired", expire);
      window.removeEventListener("storage", sync);
    };
  }, []);
  const session = useLoad(
    async () => (token ? (await request<User>("/user/me")).data : null),
    [token],
  );
  if (!token)
    return (
      <Login
        expired={expired}
        onLogin={(value) => {
          localStorage.setItem(sessionKey, value);
          setExpired(false);
          setToken(value);
        }}
      />
    );
  if (session.error)
    return <Notice retry={session.refresh}>{session.error}</Notice>;
  if (!session.data || session.loading) return <Busy />;
  return (
    <Console
      user={session.data}
      logout={() => {
        localStorage.removeItem(sessionKey);
        setToken(null);
        setExpired(false);
        navigate("/", { replace: true });
      }}
    />
  );
}
createRoot(document.getElementById("root")!).render(
  <BrowserRouter>
    <App />
  </BrowserRouter>,
);
