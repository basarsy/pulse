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
 * `rejected` (no refresh token, or the server refused it with 400/401/403: the session is over) or
 * `unreachable` (network error, server error, or a proxy status such as 408/429: the session may
 * still be alive).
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

/** Statuses with which the server refuses the refresh token itself; anything else may be transient. */
const REFUSED = new Set([400, 401, 403]);

/**
 * Runs `task` while holding a lock shared by all of this origin's tabs, so tabs refresh one at a
 * time. Without it, tabs whose sockets close at the same expiry would all send the same refresh
 * token; all but one would be refused, and a refused tab could end the session before the winner
 * has stored the new pair. Browsers without the Web Locks API fall back to the storage check in
 * `sessionRotatedElsewhere`.
 */
function withRefreshLock<T>(task: () => Promise<T>): Promise<T> {
  const locks = typeof navigator !== 'undefined' ? navigator.locks : undefined;
  // request() resolves with the callback's awaited result; this TypeScript lib types it as Promise<Promise<T>>.
  return locks ? (locks.request('pulse-token-refresh', task) as unknown as Promise<T>) : task();
}

function refresh(): Promise<RefreshOutcome> {
  const observedRefreshToken = tokens.refresh();
  if (!observedRefreshToken) {
    return Promise.resolve('rejected');
  }
  if (!refreshInFlight) {
    refreshInFlight = withRefreshLock(async (): Promise<RefreshOutcome> => {
      // Another tab may have refreshed while this one waited for the lock: use its pair.
      const refreshToken = tokens.refresh();
      if (!refreshToken) {
        return 'rejected';
      }
      if (refreshToken !== observedRefreshToken) {
        return 'refreshed';
      }
      const failed = (outcome: RefreshOutcome) => (sessionRotatedElsewhere(refreshToken) ? 'refreshed' : outcome);
      try {
        const response = await fetch(`${API_URL}/auth/refresh`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ refreshToken }),
        });
        if (!response.ok) {
          return failed(REFUSED.has(response.status) ? 'rejected' : 'unreachable');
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
    }).finally(() => {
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

  if (response.status === 401) {
    const outcome = await refresh();
    if (outcome === 'refreshed') {
      response = await send(path, init);
    }
    // End the session only when the server refused it; during an outage the user stays signed in.
    if (response.status === 401 && outcome === 'rejected' && tokens.access()) {
      endSession();
    }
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
