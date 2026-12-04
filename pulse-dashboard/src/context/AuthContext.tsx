import React, { useCallback, useEffect, useState } from 'react';
import { logoutSession } from '../api/client';
import { authApi } from '../api/endpoints';
import { SESSION_EXPIRED_EVENT, tokens } from '../api/tokens';
import { ADMIN_ROLES, STAFF_ROLES, type AuthResponse, type User } from '../api/types';
import { AuthContext } from './auth';

export const AuthProvider: React.FC<{ children: React.ReactNode }> = ({ children }) => {
  const [user, setUser] = useState<User | null>(null);
  const [restoring, setRestoring] = useState<boolean>(!!tokens.access());

  const startSession = useCallback((auth: AuthResponse) => {
    tokens.set(auth.accessToken, auth.refreshToken);
    setUser(auth.user);
  }, []);

  const logout = useCallback(() => {
    // Not awaited: sign-out must not wait on the network. logoutSession clears the tokens itself.
    void logoutSession();
    setUser(null);
  }, []);

  // Restore the session after a reload (the API client refreshes an expired access token). A
  // session the server refuses is ended by the client itself; any other failure (backend down)
  // keeps the tokens, so the next reload can restore the session.
  useEffect(() => {
    if (!tokens.access()) {
      return;
    }
    authApi.me()
      .then(setUser)
      .catch(() => undefined)
      .finally(() => setRestoring(false));
  }, []);

  useEffect(() => {
    const onExpired = () => setUser(null);
    window.addEventListener(SESSION_EXPIRED_EVENT, onExpired);
    return () => window.removeEventListener(SESSION_EXPIRED_EVENT, onExpired);
  }, []);

  const login = useCallback(async (email: string, password: string) => {
    startSession(await authApi.login(email, password));
  }, [startSession]);

  const register = useCallback(async (fullName: string, email: string, password: string) => {
    startSession(await authApi.register(fullName, email, password));
  }, [startSession]);

  const isAdmin = !!user?.roles.some(role => ADMIN_ROLES.includes(role));
  const canRegisterVehicles = !!user?.roles.some(role => STAFF_ROLES.includes(role));

  return (
    <AuthContext.Provider value={{ user, isAuthenticated: !!user, isAdmin, canRegisterVehicles, restoring, login, register, logout }}>
      {children}
    </AuthContext.Provider>
  );
};
