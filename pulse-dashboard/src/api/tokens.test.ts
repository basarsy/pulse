import { beforeEach, describe, expect, it } from 'vitest';
import { crossTabSessionChange, tokens } from './tokens';

function jwt(payload: object): string {
  const encode = (value: object) =>
    btoa(JSON.stringify(value)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
  return `${encode({ alg: 'HS256' })}.${encode(payload)}.signature`;
}

describe('tokens.accessExpiresAt', () => {
  beforeEach(() => localStorage.clear());

  it('returns the exp claim in milliseconds', () => {
    tokens.set(jwt({ exp: 2000000000 }), 'refresh-1');
    expect(tokens.accessExpiresAt()).toBe(2000000000 * 1000);
  });

  it('returns null for an undecodable token', () => {
    tokens.set('garbage', 'refresh-1');
    expect(tokens.accessExpiresAt()).toBeNull();
  });

  it('returns null when no token is stored', () => {
    expect(tokens.accessExpiresAt()).toBeNull();
  });
});

describe('crossTabSessionChange', () => {
  const ada = jwt({ sub: 'user-ada', exp: 2000000000 });
  const adaRotated = jwt({ sub: 'user-ada', exp: 2000000900 });
  const bob = jwt({ sub: 'user-bob', exp: 2000000000 });

  it('reports a sign-out when another tab removes the refresh token', () => {
    expect(crossTabSessionChange({ key: 'pulse.refreshToken', oldValue: 'r1', newValue: null })).toBe('signed-out');
  });

  it('reports a sign-out when another tab clears storage', () => {
    expect(crossTabSessionChange({ key: null, oldValue: null, newValue: null })).toBe('signed-out');
  });

  it('ignores a rotation of the same user\'s tokens', () => {
    expect(crossTabSessionChange({ key: 'pulse.accessToken', oldValue: ada, newValue: adaRotated })).toBeNull();
    expect(crossTabSessionChange({ key: 'pulse.refreshToken', oldValue: 'r1', newValue: 'r2' })).toBeNull();
  });

  it('reports a sign-in when another tab stores a different user\'s token', () => {
    expect(crossTabSessionChange({ key: 'pulse.accessToken', oldValue: ada, newValue: bob })).toBe('signed-in');
  });

  it('reports a sign-in when another tab signs in where nobody was', () => {
    expect(crossTabSessionChange({ key: 'pulse.accessToken', oldValue: null, newValue: ada })).toBe('signed-in');
  });

  it('ignores keys that are not the session\'s', () => {
    expect(crossTabSessionChange({ key: 'theme', oldValue: 'dark', newValue: null })).toBeNull();
  });
});
