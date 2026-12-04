import { SESSION_EXPIRED_EVENT, tokens } from './tokens';
import type { AuthResponse } from './types';

// Same-origin: proxied by Vite in dev, by nginx in Docker and by the ingress in Kubernetes.
export const API_URL = '/api/v1';

export class ApiError extends Error {
  constructor(public readonly status: number, message: string) {
    super(message);
  }
}

/**
 * How a refresh ended: `refreshed` (a usable token pair is stored, possibly rotated by another tab),
 * `rejected` (no refresh token, or the server refused it: the session is over) or `unreachable`
 * (network or server error: the session may still be alive).
 */
type RefreshOutcome = 'refreshed' | 'rejected' | 'unreachable';

let refreshInFlight: Promise<RefreshOutcome> | null = null;

/**
 * Tabs share one token pair in localStorage and refresh tokens rotate, so a refresh can fail
 * because another tab already rotated the token we sent. Then the stored token has changed and the
 * session is still alive.
 */
function sessionRotatedElsewhere(sentRefreshToken: string): boolean {
  const current = tokens.refresh();
  return current !== null && current !== sentRefreshToken;
}

function refresh(): Promise<RefreshOutcome> {
  const refreshToken = tokens.refresh();
  if (!refreshToken) {
    return Promise.resolve('rejected');
  }
  if (!refreshInFlight) {
    refreshInFlight = (async (): Promise<RefreshOutcome> => {
      const failed = (outcome: RefreshOutcome) => (sessionRotatedElsewhere(refreshToken) ? 'refreshed' : outcome);
      try {
        const response = await fetch(`${API_URL}/auth/refresh`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ refreshToken }),
        });
        if (!response.ok) {
          return failed(response.status >= 400 && response.status < 500 ? 'rejected' : 'unreachable');
        }
        const body = (await response.json()) as AuthResponse;
        // Storage changed while the request was in flight (logout, or a new login or rotation in
        // another tab): writing this response would restore a session that has since ended.
        if (tokens.refresh() !== refreshToken) {
          return failed('rejected');
        }
        tokens.set(body.accessToken, body.refreshToken);
        return 'refreshed';
      } catch {
        return failed('unreachable');
      }
    })().finally(() => {
      refreshInFlight = null;
    });
  }
  return refreshInFlight;
}

/**
 * Exchanges the refresh token for a new token pair. Concurrent callers share one request, so a
 * burst of 401s (several requests started with the same expired token) refreshes only once.
 */
export async function refreshSession(): Promise<boolean> {
  return (await refresh()) === 'refreshed';
}

/**
 * Clears the local tokens, then revokes the session on the server. Clearing first means a reload
 * or a closed tab mid-request cannot bring the session back, and a late response cannot wipe a new
 * login; `keepalive` lets the request outlive the page. Uses fetch directly so a 401 here cannot
 * trigger a refresh or end-session loop.
 */
export async function logoutSession(): Promise<void> {
  const refreshToken = tokens.refresh();
  tokens.clear();
  if (!refreshToken) {
    return;
  }
  try {
    await fetch(`${API_URL}/auth/logout`, {
      method: 'POST',
      keepalive: true,
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ refreshToken }),
    });
  } catch {
    // best effort: the local session has already ended
  }
}

function endSession() {
  tokens.clear();
  window.dispatchEvent(new Event(SESSION_EXPIRED_EVENT));
}

/** Refresh an access token this close to expiry before using it for a long-lived connection. */
const FRESHNESS_MARGIN_MS = 30_000;

/**
 * Makes sure the stored access token is usable before (re)connecting, refreshing it if it expires
 * soon. Returns false when the session is over (the token expired or is missing and the refresh was
 * refused); the session has then been ended. A server that cannot be reached does not end it.
 */
export async function ensureFreshAccessToken(): Promise<boolean> {
  const expiresAt = tokens.accessExpiresAt();
  if (expiresAt !== null && expiresAt - Date.now() >= FRESHNESS_MARGIN_MS) {
    return true;
  }
  const outcome = await refresh();
  if (outcome !== 'rejected') {
    return true;
  }
  const current = tokens.accessExpiresAt();
  if (current !== null && current > Date.now()) {
    return true;
  }
  endSession();
  return false;
}

async function send(path: string, init: RequestInit): Promise<Response> {
  const accessToken = tokens.access();
  return fetch(`${API_URL}${path}`, {
    ...init,
    headers: {
      'Content-Type': 'application/json',
      ...(accessToken ? { Authorization: `Bearer ${accessToken}` } : {}),
      ...init.headers,
    },
  });
}

/**
 * Calls the API with the current access token. On 401 the session is refreshed once and the
 * request retried; if that is not possible the session ends.
 */
export async function request<T>(path: string, init: RequestInit = {}): Promise<T> {
  let response = await send(path, init);

  if (response.status === 401 && tokens.refresh()) {
    if (await refreshSession()) {
      response = await send(path, init);
    }
  }
  if (response.status === 401 && tokens.access()) {
    endSession();
  }
  if (!response.ok) {
    const body = await response.json().catch(() => ({}));
    // Validation errors carry the reasons in `details`; their `message` is only "Validation failed".
    const reasons = Array.isArray(body.details) && body.details.length ? body.details.join('; ') : null;
    throw new ApiError(response.status, reasons || body.message || `Request failed (${response.status})`);
  }
  if (response.status === 204) {
    return undefined as T;
  }
  const text = await response.text();
  return (text ? JSON.parse(text) : undefined) as T;
}

export const http = {
  get: <T>(path: string) => request<T>(path),
  post: <T>(path: string, body?: unknown) =>
    request<T>(path, { method: 'POST', body: body === undefined ? undefined : JSON.stringify(body) }),
  delete: <T>(path: string) => request<T>(path, { method: 'DELETE' }),
};
