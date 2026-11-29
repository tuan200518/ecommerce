import { createContext, ReactNode, useCallback, useContext, useEffect, useMemo, useState } from 'react';
import { api, hasSessionHint, refreshSession, reloadSession, setSession } from '../api/client';
import type { MfaChallenge, TokenResponse, User } from '../api/types';

export const STAFF_ROLES = ['ADMIN', 'PRODUCT_MANAGER', 'WAREHOUSE_MANAGER', 'ANALYST', 'SUPPORT_AGENT'];

interface AuthState {
  user: User | null;
  loading: boolean;
  /** Nhân viên bắt buộc MFA nhưng chưa thiết lập – chỉ vào được trang Bảo mật. */
  mfaSetupRequired: boolean;
  /** Trả về mfaToken nếu tài khoản bật xác thực 2 lớp (gọi tiếp loginMfa). */
  login: (email: string, password: string) => Promise<{ user: User } | { mfaToken: string }>;
  loginMfa: (mfaToken: string, code: string) => Promise<User>;
  register: (email: string, password: string, fullName: string, referralCode?: string) => Promise<User>;
  logout: () => void;
  /** Lấy lại token + thông tin tài khoản mới nhất (vd. sau khi bật MFA). */
  reload: () => Promise<void>;
  hasRole: (...roles: string[]) => boolean;
  isStaff: boolean;
}

const AuthContext = createContext<AuthState | null>(null);

export function AuthProvider({ children }: { children: ReactNode }) {
  const [user, setUser] = useState<User | null>(null);
  const [mfaSetupRequired, setMfaSetupRequired] = useState(false);
  const [loading, setLoading] = useState(hasSessionHint);

  useEffect(() => {
    const onUnauthorized = () => { setUser(null); setMfaSetupRequired(false); };
    const onRefreshed = (e: Event) => {
      const res = (e as CustomEvent<TokenResponse>).detail;
      setUser(res.user);
      setMfaSetupRequired(res.mfaSetupRequired);
    };
    window.addEventListener('shop:unauthorized', onUnauthorized);
    window.addEventListener('shop:refreshed', onRefreshed);
    if (hasSessionHint()) refreshSession().catch(() => undefined).finally(() => setLoading(false));
    return () => {
      window.removeEventListener('shop:unauthorized', onUnauthorized);
      window.removeEventListener('shop:refreshed', onRefreshed);
    };
  }, []);

  const signedIn = (res: TokenResponse) => {
    setSession(res);
    setUser(res.user);
    setMfaSetupRequired(res.mfaSetupRequired);
    return res.user;
  };

  const login = useCallback(async (email: string, password: string) => {
    const res = await api.post<TokenResponse | MfaChallenge>('/api/auth/login', { email, password });
    return res.accessToken === null ? { mfaToken: res.mfaToken } : { user: signedIn(res) };
  }, []);

  const loginMfa = useCallback(
    (mfaToken: string, code: string) => api.post<TokenResponse>('/api/auth/login/mfa', { mfaToken, code }).then(signedIn),
    [],
  );

  const register = useCallback(
    (email: string, password: string, fullName: string, referralCode?: string) =>
      api.post<TokenResponse>('/api/auth/register', { email, password, fullName, referralCode: referralCode || undefined })
        .then(signedIn),
    [],
  );

  const logout = useCallback(() => {
    // Gửi yêu cầu thu hồi trước khi xóa token trong bộ nhớ
    api.post('/api/auth/logout').catch(() => undefined).finally(() => setSession(null));
    setUser(null);
    setMfaSetupRequired(false);
  }, []);

  const reload = useCallback(() => (hasSessionHint() ? reloadSession() : Promise.resolve()), []);

  const value = useMemo<AuthState>(() => {
    const hasRole = (...roles: string[]) => !!user && roles.some((r) => user.roles.includes(r));
    return { user, loading, mfaSetupRequired, login, loginMfa, register, logout, reload, hasRole, isStaff: hasRole(...STAFF_ROLES) };
  }, [user, loading, mfaSetupRequired, login, loginMfa, register, logout, reload]);

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

export function useAuth(): AuthState {
  const ctx = useContext(AuthContext);
  if (!ctx) throw new Error('useAuth phải nằm trong AuthProvider');
  return ctx;
}
