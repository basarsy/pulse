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

/** A claim of a JWT, or undefined if the token can't be decoded. */
function claim(token: string, name: string): unknown {
  try {
    const payload = token.split('.')[1].replace(/-/g, '+').replace(/_/g, '/');
    return (JSON.parse(atob(payload)) as Record<string, unknown>)[name];
  } catch {
    return undefined;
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
    const exp = claim(token, 'exp');
    return typeof exp === 'number' ? exp * 1000 : null;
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

/**
 * What another tab's change to storage (a `storage` event) means for this tab's session. Tabs share
 * one token pair, so a sign-out elsewhere ends this tab's session too, and a sign-in elsewhere (a
 * different user, or someone where nobody was) replaces it. A rotation keeps the same user and needs
 * nothing: requests read the new tokens from storage.
 */
export function crossTabSessionChange(
  event: Pick<StorageEvent, 'key' | 'oldValue' | 'newValue'>,
): 'signed-out' | 'signed-in' | null {
  if (event.key === null || (event.key === REFRESH && event.newValue === null)) {
    return 'signed-out';
  }
  if (event.key === ACCESS && event.newValue !== null) {
    const before = event.oldValue === null ? undefined : claim(event.oldValue, 'sub');
    return claim(event.newValue, 'sub') !== before ? 'signed-in' : null;
  }
  return null;
}
