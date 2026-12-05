import { act } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { authApi } from '../api/endpoints';
import { tokens } from '../api/tokens';
import type { User } from '../api/types';
import { flush, render } from '../test/render';
import { AuthProvider } from './AuthContext';
import { useAuth } from './auth';

function jwt(payload: object): string {
  const encode = (value: object) =>
    btoa(JSON.stringify(value)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
  return `${encode({ alg: 'HS256' })}.${encode(payload)}.signature`;
}

const ada = { id: 'user-ada', email: 'ada@example.com', fullName: 'Ada', roles: ['OWNER'] } as User;
const bob = { id: 'user-bob', email: 'bob@example.com', fullName: 'Bob', roles: ['OWNER'] } as User;

function SignedInAs() {
  const { user } = useAuth();
  return <span>{user ? user.fullName : 'signed out'}</span>;
}

/** What another tab's write to localStorage looks like to this tab. */
function storageChange(key: string | null, oldValue: string | null, newValue: string | null) {
  act(() => {
    window.dispatchEvent(new StorageEvent('storage', { key, oldValue, newValue }));
  });
}

describe('AuthProvider across tabs', () => {
  let unmount: () => void = () => undefined;

  beforeEach(() => {
    localStorage.clear();
    tokens.set(jwt({ sub: 'user-ada', exp: 2000000000 }), 'refresh-ada');
  });

  afterEach(() => {
    unmount();
    vi.restoreAllMocks();
  });

  it('signs this tab out when another tab signs out', async () => {
    vi.spyOn(authApi, 'me').mockResolvedValue(ada);
    const view = await render(<AuthProvider><SignedInAs /></AuthProvider>);
    unmount = view.unmount;
    await flush();
    expect(view.container.textContent).toBe('Ada');

    localStorage.clear();
    storageChange('pulse.refreshToken', 'refresh-ada', null);

    expect(view.container.textContent).toBe('signed out');
  });

  it('switches to the user another tab signed in as', async () => {
    const me = vi.spyOn(authApi, 'me').mockResolvedValue(ada);
    const view = await render(<AuthProvider><SignedInAs /></AuthProvider>);
    unmount = view.unmount;
    await flush();

    const bobToken = jwt({ sub: 'user-bob', exp: 2000000000 });
    tokens.set(bobToken, 'refresh-bob');
    me.mockResolvedValue(bob);
    storageChange('pulse.accessToken', jwt({ sub: 'user-ada', exp: 2000000000 }), bobToken);
    await flush();

    expect(view.container.textContent).toBe('Bob');
  });
});
