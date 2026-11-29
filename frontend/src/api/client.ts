import type { TokenResponse } from './types';

const BASE = (import.meta.env.VITE_API_URL as string | undefined) ?? '';
/** Chỉ là dấu "trình duyệt này từng đăng nhập" để khỏi gọi refresh cho khách vãng lai – không chứa bí mật. */
const SESSION_HINT = 'shop.session';

export class ApiError extends Error {
  constructor(public status: number, message: string, public errors?: Record<string, string>) {
    super(message);
  }
}

// Access token chỉ nằm trong bộ nhớ (mất khi tải lại trang, lấy lại bằng refresh token trong cookie HttpOnly)
// → mã độc chèn vào trang không đọc được token từ localStorage để mang đi dùng lâu dài.
let accessToken: string | null = null;
let expiresAt = 0;

export function hasSessionHint(): boolean {
  try {
    localStorage.removeItem('shop.token'); // token lưu bởi phiên bản trước 2.4
    return localStorage.getItem(SESSION_HINT) === '1';
  } catch {
    return true;
  }
}

export function setSession(res: TokenResponse | null) {
  accessToken = res?.accessToken ?? null;
  expiresAt = res ? Date.now() + res.expiresIn * 1000 : 0;
  try {
    if (res) localStorage.setItem(SESSION_HINT, '1');
    else localStorage.removeItem(SESSION_HINT);
  } catch {
    /* bỏ qua: trình duyệt chặn storage */
  }
}

let refreshing: Promise<TokenResponse | null> | null = null;

/**
 * Làm mới phiên; nhiều request cùng lúc dùng chung một lần gọi.
 * Trả về null khi phiên đã kết thúc; ném lỗi khi máy chủ tạm thời không phản hồi (không đăng xuất người dùng).
 */
export function refreshSession(): Promise<TokenResponse | null> {
  refreshing ??= (async () => {
    const res = await fetch(`${BASE}/api/auth/refresh`, { method: 'POST', credentials: 'include' });
    if (res.status === 401) {
      setSession(null);
      window.dispatchEvent(new Event('shop:unauthorized'));
      return null;
    }
    if (!res.ok) throw new ApiError(res.status, 'Không làm mới được phiên đăng nhập, vui lòng thử lại');
    const body = (await res.json()) as TokenResponse;
    setSession(body);
    window.dispatchEvent(new CustomEvent('shop:refreshed', { detail: body }));
    return body;
  })().finally(() => { refreshing = null; });
  return refreshing;
}

/** Lấy lại phiên với dữ liệu MỚI: lần làm mới đang chạy dở có thể bắt đầu trước thay đổi vừa thực hiện. */
export async function reloadSession(): Promise<void> {
  if (refreshing) await refreshing.catch(() => undefined);
  await refreshSession();
}

/** Access token còn hạn (làm mới trước nếu sắp hết hạn); null nếu chưa đăng nhập. */
async function freshToken(): Promise<string | null> {
  if (accessToken && expiresAt - Date.now() < 30_000) await refreshSession().catch(() => undefined);
  return accessToken;
}

type Query = Record<string, string | number | boolean | undefined | null>;

function buildUrl(path: string, query?: Query): string {
  const params = new URLSearchParams();
  if (query) {
    Object.entries(query).forEach(([k, v]) => {
      if (v !== undefined && v !== null && v !== '') params.append(k, String(v));
    });
  }
  const qs = params.toString();
  return `${BASE}${path}${qs ? `?${qs}` : ''}`;
}

/** URL cho EventSource (SSE): token đi qua query param vì EventSource không gửi được header. */
export async function streamUrl(path: string): Promise<string> {
  return buildUrl(path, { access_token: (await freshToken()) ?? undefined });
}

async function send(method: string, path: string, body?: unknown, query?: Query): Promise<Response> {
  const headers: Record<string, string> = { Accept: 'application/json' };
  const token = await freshToken();
  if (token) headers.Authorization = `Bearer ${token}`;
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  return fetch(buildUrl(path, query), {
    method,
    headers,
    credentials: 'include',
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
}

async function request<T>(method: string, path: string, body?: unknown, query?: Query): Promise<T> {
  let res = await send(method, path, body, query);
  // Phiên bị thu hồi / token hết hạn: thử làm mới đúng một lần rồi gửi lại
  if (res.status === 401 && accessToken) {
    if (await refreshSession().catch(() => null)) res = await send(method, path, body, query);
  }
  if (!res.ok) {
    let message = `Lỗi ${res.status}`;
    let errors: Record<string, string> | undefined;
    try {
      const data = await res.json();
      message = data.detail ?? data.message ?? message;
      errors = data.errors;
    } catch {
      /* body không phải JSON */
    }
    throw new ApiError(res.status, message, errors);
  }
  if (res.status === 204) return undefined as T;
  const text = await res.text();
  return (text ? JSON.parse(text) : undefined) as T;
}

export const api = {
  get: <T>(path: string, query?: Query) => request<T>('GET', path, undefined, query),
  post: <T>(path: string, body?: unknown) => request<T>('POST', path, body ?? {}),
  put: <T>(path: string, body?: unknown) => request<T>('PUT', path, body ?? {}),
  del: <T>(path: string) => request<T>('DELETE', path),
};
