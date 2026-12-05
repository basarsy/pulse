import { act } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { authApi } from '../api/endpoints';
import { tokens } from '../api/tokens';
import type { User } from '../api/types';
import { flush, render } from '../test/render';
import { AuthProvider } from './AuthContext';
import { NotificationProvider } from './NotificationContext';
import { useNotifications, type NotificationContextType } from './notifications';

function jwt(payload: object): string {
  const encode = (value: object) =>
    btoa(JSON.stringify(value)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
  return `${encode({ alg: 'HS256' })}.${encode(payload)}.signature`;
}

const ada = { id: 'user-ada', email: 'ada@example.com', fullName: 'Ada', roles: ['OWNER'] } as User;

let notifications: NotificationContextType;
function Capture() {
  notifications = useNotifications();
  return null;
}

describe('NotificationProvider', () => {
  let unmount: () => void = () => undefined;

  beforeEach(async () => {
    localStorage.clear();
    tokens.set(jwt({ sub: 'user-ada', exp: 2000000000 }), 'refresh-ada');
    vi.spyOn(authApi, 'me').mockResolvedValue(ada);
    const view = await render(<AuthProvider><NotificationProvider><Capture /></NotificationProvider></AuthProvider>);
    unmount = view.unmount;
    await flush();
  });

  afterEach(() => {
    unmount();
    vi.restoreAllMocks();
  });

  it('forgets the previous user\'s notifications on sign-out', () => {
    act(() => notifications.addNotification('UNLOCK completed'));
    expect(notifications.notifications).toHaveLength(1);

    localStorage.clear();
    act(() => {
      window.dispatchEvent(new StorageEvent('storage', { key: 'pulse.refreshToken', oldValue: 'refresh-ada', newValue: null }));
    });

    expect(notifications.notifications).toEqual([]);
  });

  it('keeps only the most recent 50', () => {
    act(() => {
      for (let i = 0; i < 60; i++) {
        notifications.addNotification(`event ${i}`);
      }
    });

    expect(notifications.notifications).toHaveLength(50);
    expect(notifications.notifications[0].message).toBe('event 59');
  });
});
