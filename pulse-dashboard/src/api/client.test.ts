import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiError, ensureFreshAccessToken, logoutSession, refreshSession, request } from './client';
import { SESSION_EXPIRED_EVENT, tokens } from './tokens';

function jwt(payload: object): string {
  const encode = (value: object) =>
    btoa(JSON.stringify(value)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
  return `${encode({ alg: 'HS256' })}.${encode(payload)}.signature`;
}

/** An access token expiring `seconds` from now (negative: already expired). */
function accessExpiringIn(seconds: number): string {
  return jwt({ exp: Math.floor(Date.now() / 1000) + seconds });
}

/** A minimal LockManager: requests for the lock run one after another, like the browser's. */
function serialLocks() {
  let tail: Promise<unknown> = Promise.resolve();
  return {
    request<T>(_name: string, callback: () => Promise<T>): Promise<T> {
      const run = tail.then(callback);
      tail = run.catch(() => undefined);
      return run;
    },
  };
}

function json(status: number, body: unknown = {}): Response {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
}

describe('api client', () => {
  const fetchMock = vi.fn();

  beforeEach(() => {
    localStorage.clear();
    fetchMock.mockReset();
    vi.stubGlobal('fetch', fetchMock);
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('sends the access token', async () => {
    tokens.set('access-1', 'refresh-1');
    fetchMock.mockResolvedValueOnce(json(200, { ok: true }));

    await request('/vehicles');

    const [, init] = fetchMock.mock.calls[0];
    expect(init.headers.Authorization).toBe('Bearer access-1');
  });

  it('refreshes once on 401 and retries with the new token', async () => {
    tokens.set('expired', 'refresh-1');
    fetchMock
      .mockResolvedValueOnce(json(401))
      .mockResolvedValueOnce(json(200, { accessToken: 'access-2', refreshToken: 'refresh-2' }))
      .mockResolvedValueOnce(json(200, [{ id: 'v1' }]));

    const result = await request<{ id: string }[]>('/vehicles');

    expect(result).toEqual([{ id: 'v1' }]);
    expect(fetchMock.mock.calls[1][0]).toBe('/api/v1/auth/refresh');
    expect(JSON.parse(fetchMock.mock.calls[1][1].body)).toEqual({ refreshToken: 'refresh-1' });
    expect(fetchMock.mock.calls[2][1].headers.Authorization).toBe('Bearer access-2');
    expect(tokens.refresh()).toBe('refresh-2');
  });

  it('shares one refresh between concurrent 401s', async () => {
    tokens.set('expired', 'refresh-1');
    let releaseRefresh: (value: Response) => void = () => {};
    fetchMock.mockImplementation((url: string) => {
      if (url === '/api/v1/auth/refresh') {
        return new Promise<Response>(resolve => { releaseRefresh = resolve; });
      }
      return Promise.resolve(tokens.access() === 'access-2' ? json(200, {}) : json(401));
    });

    const calls = Promise.all([request('/a'), request('/b'), request('/c')]);
    await vi.waitFor(() => expect(fetchMock.mock.calls.some(([url]) => url === '/api/v1/auth/refresh')).toBe(true));
    releaseRefresh(json(200, { accessToken: 'access-2', refreshToken: 'refresh-2' }));
    await calls;

    const refreshCalls = fetchMock.mock.calls.filter(([url]) => url === '/api/v1/auth/refresh');
    expect(refreshCalls).toHaveLength(1);
  });

  it('ends the session when the refresh token is rejected', async () => {
    tokens.set('expired', 'revoked');
    const expired = vi.fn();
    window.addEventListener(SESSION_EXPIRED_EVENT, expired);
    fetchMock.mockResolvedValueOnce(json(401)).mockResolvedValueOnce(json(401));

    await expect(request('/vehicles')).rejects.toBeInstanceOf(ApiError);

    expect(expired).toHaveBeenCalledOnce();
    expect(tokens.access()).toBeNull();
    window.removeEventListener(SESSION_EXPIRED_EVENT, expired);
  });

  it('keeps the session when the refresh cannot reach the server', async () => {
    // E.g. restoring the session after a reload during a backend outage: the user stays signed in.
    tokens.set('expired', 'refresh-1');
    const expired = vi.fn();
    window.addEventListener(SESSION_EXPIRED_EVENT, expired);
    fetchMock
      .mockResolvedValueOnce(json(401))
      .mockResolvedValueOnce(json(503));

    await expect(request('/users/me')).rejects.toMatchObject({ status: 401 });

    window.removeEventListener(SESSION_EXPIRED_EVENT, expired);
    expect(expired).not.toHaveBeenCalled();
    expect(tokens.refresh()).toBe('refresh-1');
  });

  it('does not refresh on 403 (authenticated but not allowed)', async () => {
    tokens.set('access-1', 'refresh-1');
    fetchMock.mockResolvedValueOnce(json(403, { message: 'Access denied' }));

    await expect(request('/rollouts')).rejects.toMatchObject({ status: 403, message: 'Access denied' });
    expect(fetchMock).toHaveBeenCalledOnce();
    expect(tokens.access()).toBe('access-1');
  });

  it('uses validation details as the error message', async () => {
    tokens.set('access-1', 'refresh-1');
    fetchMock.mockResolvedValueOnce(json(400, {
      message: 'Validation failed',
      details: ['stagePercentages: the last stage must be 100'],
    }));

    await expect(request('/rollouts', { method: 'POST' }))
      .rejects.toMatchObject({ status: 400, message: 'stagePercentages: the last stage must be 100' });
  });

  it('keeps the session when another tab rotated the token', async () => {
    tokens.set('expired', 'refresh-1');
    const expired = vi.fn();
    window.addEventListener(SESSION_EXPIRED_EVENT, expired);
    fetchMock
      .mockResolvedValueOnce(json(401))
      .mockImplementationOnce(() => {
        tokens.set('access-2', 'refresh-2');
        return Promise.resolve(json(401));
      })
      .mockResolvedValueOnce(json(200, { ok: true }));

    await expect(request('/vehicles')).resolves.toEqual({ ok: true });

    expect(fetchMock.mock.calls[2][1].headers.Authorization).toBe('Bearer access-2');
    expect(expired).not.toHaveBeenCalled();
    expect(tokens.refresh()).toBe('refresh-2');
    window.removeEventListener(SESSION_EXPIRED_EVENT, expired);
  });

  it('clears tokens and revokes the session on the server', async () => {
    tokens.set('access-1', 'refresh-1');
    fetchMock.mockResolvedValueOnce(new Response(null, { status: 204 }));

    await logoutSession();

    const [url, init] = fetchMock.mock.calls[0];
    expect(url).toBe('/api/v1/auth/logout');
    expect(init.method).toBe('POST');
    expect(init.keepalive).toBe(true);
    expect(JSON.parse(init.body)).toEqual({ refreshToken: 'refresh-1' });
    expect(tokens.access()).toBeNull();
    expect(tokens.refresh()).toBeNull();
  });

  it('clears tokens before the logout request completes', async () => {
    tokens.set('access-1', 'refresh-1');
    let releaseLogout: (value: Response) => void = () => {};
    fetchMock.mockReturnValueOnce(new Promise<Response>(resolve => { releaseLogout = resolve; }));

    const logout = logoutSession();

    expect(tokens.access()).toBeNull();
    expect(tokens.refresh()).toBeNull();
    // A fast re-login before the response arrives must survive it.
    tokens.set('access-2', 'refresh-2');
    releaseLogout(new Response(null, { status: 204 }));
    await logout;
    expect(tokens.refresh()).toBe('refresh-2');
  });

  it('clears tokens even when the logout request fails', async () => {
    tokens.set('access-1', 'refresh-1');
    fetchMock.mockRejectedValueOnce(new TypeError('network down'));

    await logoutSession();

    expect(tokens.access()).toBeNull();
    expect(tokens.refresh()).toBeNull();
  });

  it('discards a refresh response that arrives after logout', async () => {
    tokens.set('expired', 'refresh-1');
    let releaseRefresh: (value: Response) => void = () => {};
    fetchMock
      .mockReturnValueOnce(new Promise<Response>(resolve => { releaseRefresh = resolve; }))
      .mockResolvedValueOnce(new Response(null, { status: 204 }));

    const refreshed = refreshSession();
    await logoutSession();
    releaseRefresh(json(200, { accessToken: 'access-2', refreshToken: 'refresh-2' }));

    await expect(refreshed).resolves.toBe(false);
    expect(tokens.access()).toBeNull();
    expect(tokens.refresh()).toBeNull();
  });

  it('reports a rejected refresh as failed when storage is unchanged', async () => {
    tokens.set('expired', 'refresh-1');
    fetchMock.mockResolvedValueOnce(json(401));

    await expect(refreshSession()).resolves.toBe(false);
    expect(tokens.refresh()).toBe('refresh-1');
    // request() then ends the session: see 'ends the session when the refresh token is rejected'.
  });

  describe('ensureFreshAccessToken', () => {
    const expired = vi.fn();

    beforeEach(() => {
      expired.mockReset();
      window.addEventListener(SESSION_EXPIRED_EVENT, expired);
    });

    afterEach(() => {
      window.removeEventListener(SESSION_EXPIRED_EVENT, expired);
    });

    it('does nothing for a fresh token', async () => {
      tokens.set(accessExpiringIn(600), 'refresh-1');

      await expect(ensureFreshAccessToken()).resolves.toBe(true);

      expect(fetchMock).not.toHaveBeenCalled();
    });

    it('refreshes a token close to expiry', async () => {
      tokens.set(accessExpiringIn(10), 'refresh-1');
      const next = accessExpiringIn(900);
      fetchMock.mockResolvedValueOnce(json(200, { accessToken: next, refreshToken: 'refresh-2' }));

      await expect(ensureFreshAccessToken()).resolves.toBe(true);

      expect(tokens.access()).toBe(next);
      expect(expired).not.toHaveBeenCalled();
    });

    it('ends the session when the token expired and the refresh is rejected', async () => {
      tokens.set(accessExpiringIn(-5), 'revoked');
      fetchMock.mockResolvedValueOnce(json(401));

      await expect(ensureFreshAccessToken()).resolves.toBe(false);

      expect(expired).toHaveBeenCalledOnce();
      expect(tokens.access()).toBeNull();
      expect(tokens.refresh()).toBeNull();
    });

    it('ends the session when another tab signed out (storage cleared)', async () => {
      await expect(ensureFreshAccessToken()).resolves.toBe(false);

      expect(fetchMock).not.toHaveBeenCalled();
      expect(expired).toHaveBeenCalledOnce();
    });

    it('keeps a still-valid token when the refresh is rejected', async () => {
      const current = accessExpiringIn(10);
      tokens.set(current, 'revoked');
      fetchMock.mockResolvedValueOnce(json(401));

      await expect(ensureFreshAccessToken()).resolves.toBe(true);

      expect(tokens.access()).toBe(current);
      expect(expired).not.toHaveBeenCalled();
    });

    it('uses the token another tab refreshed while it waited, without calling the server', async () => {
      // Every tab's socket closes at the same expiry, so tabs refresh at the same moment. Tab A
      // holds the cross-tab refresh lock; this tab must wait for it instead of sending the same
      // refresh token, which the server would reject (it has just been rotated).
      const locks = serialLocks();
      vi.stubGlobal('navigator', { locks });
      tokens.set(accessExpiringIn(-5), 'refresh-1');
      fetchMock.mockResolvedValue(json(401));
      let releaseTabA!: () => void;
      void locks.request('pulse-token-refresh', () => new Promise<void>(resolve => { releaseTabA = resolve; }));

      const result = ensureFreshAccessToken();
      await Promise.resolve();
      const next = accessExpiringIn(900);
      tokens.set(next, 'refresh-2'); // tab A stores its refreshed pair, then releases the lock
      releaseTabA();

      await expect(result).resolves.toBe(true);
      expect(fetchMock).not.toHaveBeenCalled();
      expect(tokens.access()).toBe(next);
      expect(expired).not.toHaveBeenCalled();
    });

    it('keeps the session when a proxy answers the refresh with 429', async () => {
      tokens.set(accessExpiringIn(-5), 'refresh-1');
      fetchMock.mockResolvedValueOnce(json(429));

      await expect(ensureFreshAccessToken()).resolves.toBe(true);

      expect(tokens.refresh()).toBe('refresh-1');
      expect(expired).not.toHaveBeenCalled();
    });

    it('keeps the session while the server is unreachable', async () => {
      tokens.set(accessExpiringIn(-5), 'refresh-1');
      fetchMock.mockRejectedValueOnce(new TypeError('network down'));

      await expect(ensureFreshAccessToken()).resolves.toBe(true);

      expect(tokens.refresh()).toBe('refresh-1');
      expect(expired).not.toHaveBeenCalled();
    });
  });

  it('falls back to message without details', async () => {
    tokens.set('access-1', 'refresh-1');
    fetchMock.mockResolvedValueOnce(json(409, { message: 'Cannot start campaign in status: COMPLETED' }));

    await expect(request('/rollouts/x/start', { method: 'POST' }))
      .rejects.toMatchObject({ status: 409, message: 'Cannot start campaign in status: COMPLETED' });
  });
});
