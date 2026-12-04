import { beforeEach, describe, expect, it } from 'vitest';
import { tokens } from './tokens';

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
