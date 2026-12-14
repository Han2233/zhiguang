import { FormEvent, useEffect, useState } from "react";
import { useLocation, useNavigate } from "react-router-dom";
import { useAuth } from "@/context/AuthContext";
import { ProfileIcon } from "@/components/icons/Icon";
import { authService, demoLoginEnabled } from "@/services/authService";
import AccountFormLayout from "./AccountFormLayout";
import styles from "./AccountForm.module.css";

type LocationState = {
  from?: string;
};

const LoginPage = () => {
  const navigate = useNavigate();
  const location = useLocation();
  const { login, isLoading, user } = useAuth();
  const [identifier, setIdentifier] = useState("");
  const [code, setCode] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState<"code" | "demo" | null>(null);
  const [sendingCode, setSendingCode] = useState(false);
  const [countdown, setCountdown] = useState(0);

  const from = (location.state as LocationState | undefined)?.from ?? "/";

  useEffect(() => {
    if (!isLoading && user) {
      navigate(from, { replace: true });
    }
  }, [isLoading, user, navigate, from]);

  useEffect(() => {
    if (countdown <= 0) return;
    const timer = window.setTimeout(() => setCountdown(prev => prev - 1), 1000);
    return () => window.clearTimeout(timer);
  }, [countdown]);

  const signIn = async (method: "code" | "demo") => {
    if (submitting || sendingCode) return;
    setError(null);
    setSubmitting(method);

    try {
      await login(method === "demo" ? "demo" : { identifierType: "PHONE", identifier, code });
    } catch (err) {
      const message = err instanceof Error ? err.message : "登录失败，请稍后重试";
      setError(message);
    } finally {
      setSubmitting(null);
    }
  };

  const handleSubmit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (identifier && code) void signIn("code");
  };

  const handleSendCode = async () => {
    if (!identifier) {
      setError("请先填写账号信息");
      return;
    }
    setError(null);
    setSendingCode(true);
    try {
      const response = await authService.sendCode({
        scene: "LOGIN",
        identifierType: "PHONE",
        identifier
      });
      setCountdown(Math.max(1, response.expireSeconds ?? 300));
    } catch (err) {
      const info = err instanceof Error ? err.message : "验证码发送失败";
      setError(info);
    } finally {
      setSendingCode(false);
    }
  };

  const busy = submitting !== null || sendingCode;

  return (
    <AccountFormLayout title="登录知光">
      <form className={styles.form} onSubmit={handleSubmit}>

        <div className={styles.field}>
          <label className={styles.label} htmlFor="identifier">
            手机号
          </label>
          <input
            id="identifier"
            className={styles.input}
            value={identifier}
            onChange={event => setIdentifier(event.target.value)}
            placeholder="请输入手机号"
            type="tel"
            autoComplete="tel"
          />
        </div>
        <div className={styles.field}>
          <label className={styles.label} htmlFor="code">
            验证码
          </label>
          <div className={styles.codeRow}>
            <input
              id="code"
              className={styles.input}
              value={code}
              onChange={event => setCode(event.target.value)}
              placeholder="请输入验证码"
              autoComplete="one-time-code"
              inputMode="numeric"
            />
            <button
              type="button"
              className={styles.codeButton}
              disabled={busy || countdown > 0}
              onClick={handleSendCode}
            >
              {countdown > 0 ? `${countdown}s` : "获取验证码"}
            </button>
          </div>
        </div>

        {error ? <div className={styles.error} role="alert">{error}</div> : null}

        <div className={styles.actions}>
          <button type="submit" className={styles.submitButton} disabled={busy || !identifier || !code}>
            {submitting === "code" ? "登录中…" : "登录"}
          </button>
          {demoLoginEnabled && (
            <button type="button" className={styles.demoButton} disabled={busy}
              aria-busy={submitting === "demo"} onClick={() => void signIn("demo")}>
              <ProfileIcon width={18} height={18} aria-hidden />
              {submitting === "demo" ? "登录中…" : "一键体验 · 林序"}
            </button>
          )}
          <div className={styles.switchLink}>
            还没有账号？
            <button
              type="button"
              onClick={() => navigate("/register", { state: { from } })}
            >
              前往注册
            </button>
          </div>
        </div>
      </form>
    </AccountFormLayout>
  );
};

export default LoginPage;
