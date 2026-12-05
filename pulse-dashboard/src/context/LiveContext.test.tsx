import { act } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { authApi } from '../api/endpoints';
import { tokens } from '../api/tokens';
import type { User } from '../api/types';
import { flush, render } from '../test/render';
import { AuthProvider } from './AuthContext';
import { LiveProvider } from './LiveContext';

const clients = vi.hoisted(() => [] as { active: boolean }[]);

vi.mock('@stomp/stompjs', () => ({
  Client: class {
    active = false;
    connected = false;
    constructor() {
      clients.push(this);
    }
    activate() {
      this.active = true;
    }
    deactivate() {
      this.active = false;
      return Promise.resolve();
    }
  },
}));

function jwt(payload: object): string {
  const encode = (value: object) =>
    btoa(JSON.stringify(value)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
  return `${encode({ alg: 'HS256' })}.${encode(payload)}.signature`;
}

const ada = { id: 'user-ada', email: 'ada@example.com', fullName: 'Ada', roles: ['OWNER'] } as User;
const bob = { id: 'user-bob', email: 'bob@example.com', fullName: 'Bob', roles: ['OWNER'] } as User;

describe('LiveProvider', () => {
  let unmount: () => void = () => undefined;

  beforeEach(() => {
    clients.length = 0;
    localStorage.clear();
    tokens.set(jwt({ sub: 'user-ada', exp: 2000000000 }), 'refresh-ada');
  });

  afterEach(() => {
    unmount();
    vi.restoreAllMocks();
  });

  // The server authorises subscriptions by the token sent on CONNECT: a connection opened as one
  // user must not keep streaming after another user signs in.
  it('reconnects as the new user when the signed-in user changes', async () => {
    const me = vi.spyOn(authApi, 'me').mockResolvedValue(ada);
    const view = await render(<AuthProvider><LiveProvider><span /></LiveProvider></AuthProvider>);
    unmount = view.unmount;
    await flush();
    expect(clients.map(client => client.active)).toEqual([true]);

    const bobToken = jwt({ sub: 'user-bob', exp: 2000000000 });
    tokens.set(bobToken, 'refresh-bob');
    me.mockResolvedValue(bob);
    act(() => {
      window.dispatchEvent(new StorageEvent('storage', {
        key: 'pulse.accessToken', oldValue: jwt({ sub: 'user-ada', exp: 2000000000 }), newValue: bobToken,
      }));
    });
    await flush();

    expect(clients.map(client => client.active)).toEqual([false, true]);
  });
});
