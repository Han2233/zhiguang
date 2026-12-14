import { apiFetch } from "./apiClient";
import type {
  AuthenticatedUser,
  LoginRequest,
  LoginResponse,
  LogoutRequest,
  RefreshResponse,
  RegisterRequest,
  RegisterResponse,
  SendCodeRequest,
  SendCodeResponse
} from "@/types/auth";

const AUTH_PREFIX = "/api/v1/auth";
export type LoginInput = LoginRequest | "demo";
export const demoLoginEnabled = import.meta.env.DEV &&
  import.meta.env.VITE_DEMO_LOGIN_ENABLED === "true" &&
  !import.meta.env.VITE_API_BASE_URL &&
  ["127.0.0.1", "localhost", "[::1]"].includes(window.location.hostname);

export const authService = {
  sendCode: (payload: SendCodeRequest) =>
    apiFetch<SendCodeResponse>(`${AUTH_PREFIX}/send-code`, {
      method: "POST",
      body: payload
    }),

  register: (payload: RegisterRequest) =>
    apiFetch<RegisterResponse>(`${AUTH_PREFIX}/register`, {
      method: "POST",
      body: payload
    }),

  login: (payload: LoginInput) => {
    if (payload === "demo") {
      if (!demoLoginEnabled) throw new Error("当前环境未开启体验登录");
      return apiFetch<LoginResponse>("/__dev/demo-login", { method: "POST", accessToken: null });
    }
    return apiFetch<LoginResponse>(`${AUTH_PREFIX}/login`, {
      method: "POST",
      body: payload
    });
  },

  logout: (payload: LogoutRequest, accessToken: string) =>
    apiFetch<void>(`${AUTH_PREFIX}/logout`, {
      method: "POST",
      body: payload,
      accessToken
    }),

  fetchCurrentUser: (accessToken: string) =>
    apiFetch<AuthenticatedUser>(`${AUTH_PREFIX}/me`, {
      accessToken
    }),

  refresh: (refreshToken: string) =>
    apiFetch<RefreshResponse>(`${AUTH_PREFIX}/token/refresh`, {
      method: "POST",
      body: { refreshToken },
      // 刷新接口不应携带（已过期的）access token
      accessToken: null
    })
};
