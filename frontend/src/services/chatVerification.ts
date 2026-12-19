import { ApiError } from "./apiClient.ts";

export function expiredLogin(error: unknown) {
  return error instanceof ApiError && (error.status === 401 || error.status === 403);
}

export function retryableContextCheck(error: unknown) {
  return error instanceof TypeError || error instanceof SyntaxError ||
    (error instanceof ApiError && (error.status === 408 || error.status === 429 || error.status >= 500));
}
