import { readFile } from "node:fs/promises";
import { loadEnv, type Plugin, type Connect } from "vite";

// Only the Vite process reads the private fixture. The application still authenticates
// through its normal password endpoint and issues a regular, revocable session.
export function demoLoginMiddleware(accountsFile: string): Connect.NextHandleFunction {
  return async (req, res, next) => {
    if (req.url !== "/__dev/demo-login") return next();
    res.setHeader("Cache-Control", "no-store");
    res.setHeader("Content-Type", "application/json");
    const fail = (status: number) => {
      res.statusCode = status;
      res.end(JSON.stringify({ message: "体验账号暂时无法登录，请稍后重试。" }));
    };
    if (req.method !== "POST") return fail(405);
    const { remoteAddress, localPort } = req.socket;
    const { host, origin } = req.headers;
    const loopback = ["127.0.0.1", "::1", "::ffff:127.0.0.1"].includes(remoteAddress ?? "");
    const localHost = ["127.0.0.1", "localhost", "[::1]"].some(name => host === name + ":" + localPort);
    if (!loopback || !localHost || origin !== "http://" + host) return fail(403);

    try {
      const account = JSON.parse(await readFile(accountsFile, "utf8")).lin;
      if (account?.email !== "lin@community.example.test" || account.phone !== "10000260001" ||
          !account.id || !account.password) return fail(503);

      const response = await fetch("http://127.0.0.1:8080/api/v1/auth/login", {
        method: "POST", redirect: "error", signal: AbortSignal.timeout(12_000),
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ identifierType: "EMAIL", identifier: account.email, password: account.password })
      });
      if (!response.ok) return fail(503);
      const { user, token } = await response.json();
      if (String(user?.id) !== account.id || user.phone !== account.phone ||
          !token?.accessToken || !token.refreshToken) return fail(503);
      res.end(JSON.stringify({ user, token }));
    } catch {
      fail(503);
    }
  };
}

export function demoLoginPlugin(): Plugin {
  let accountsFile: string | undefined;
  return {
    name: "zhiguang-local-demo-login",
    apply: "serve",
    config(config, { mode, isPreview }) {
      if (mode !== "development" || isPreview) return;
      accountsFile = loadEnv(mode, config.root ?? process.cwd(), "ZG_DEMO_").ZG_DEMO_ACCOUNTS_FILE;
      return { define: { "import.meta.env.VITE_DEMO_LOGIN_ENABLED": JSON.stringify(accountsFile ? "true" : "false") } };
    },
    configureServer(server) {
      if (accountsFile) server.middlewares.use(demoLoginMiddleware(accountsFile));
    }
  };
}
