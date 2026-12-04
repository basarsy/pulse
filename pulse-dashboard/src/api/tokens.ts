// Token storage. localStorage keeps the session across reloads; the trade-off (readable by
// injected scripts) is accepted for this dashboard, and access tokens are short-lived.

const ACCESS = 'pulse.accessToken';
const REFRESH = 'pulse.refreshToken';

function read(key: string): string | null {
  try {
    return localStorage.getItem(key);
  } catch {
    return null;
  }
}

export const tokens = {
  access: () => read(ACCESS),
  refresh: () => read(REFRESH),
  /** Expiry of the stored access token (ms since epoch, from its JWT `exp`), or null if unknown. */
  accessExpiresAt(): number | null {
    const token = read(ACCESS);
    if (!token) {
      return null;
    }
    try {
      const payload = token.split('.')[1].replace(/-/g, '+').replace(/_/g, '/');
      const exp = (JSON.parse(atob(payload)) as { exp?: unknown }).exp;
      return typeof exp === 'number' ? exp * 1000 : null;
    } catch {
      return null;
    }
  },
  set(accessToken: string, refreshToken: string) {
    localStorage.setItem(ACCESS, accessToken);
    localStorage.setItem(REFRESH, refreshToken);
  },
  clear() {
    localStorage.removeItem(ACCESS);
    localStorage.removeItem(REFRESH);
  },
};

/** Fired when the session cannot be recovered (refresh failed); the app returns to login. */
export const SESSION_EXPIRED_EVENT = 'pulse:session-expired';
