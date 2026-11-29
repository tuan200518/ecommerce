import { FormEvent, useCallback, useEffect, useState } from 'react';
import { api, ApiError } from '../../api/client';
import type { LoginSession, MfaSetup, MfaStatus } from '../../api/types';
import { useAuth } from '../../auth/AuthContext';
import { ErrorBox } from '../../components/Common';
import { dateTime } from '../../utils/format';

const messageOf = (err: unknown) =>
  err instanceof ApiError && err.errors ? Object.values(err.errors).join('. ') : (err as Error).message;

/** Mật khẩu, xác thực 2 lớp, xác minh email và các thiết bị đang đăng nhập. */
export default function SecurityPage() {
  const { mfaSetupRequired } = useAuth();
  return (
    <>
      {mfaSetupRequired && (
        <div className="alert alert-error">Vai trò của bạn bắt buộc dùng xác thực 2 lớp. Hãy thiết lập bên dưới để tiếp tục.</div>
      )}
      {mfaSetupRequired ? <MfaCard /> : (
        <div className="two-col">
          <div><EmailCard /><PasswordCard /><MfaCard /></div>
          <SessionsCard />
        </div>
      )}
    </>
  );
}

function EmailCard() {
  const { user } = useAuth();
  const [sent, setSent] = useState(false);
  const [error, setError] = useState<string | null>(null);
  if (!user || user.emailVerified) return null;
  return (
    <div className="card">
      <h2>Xác minh email</h2>
      <p>Địa chỉ <strong>{user.email}</strong> chưa được xác minh.</p>
      <ErrorBox error={error} />
      {sent ? <div className="alert alert-success">Đã yêu cầu gửi lại. Hãy kiểm tra hộp thư (tối đa một email mỗi phút).</div>
        : <button className="btn" onClick={() => api.post('/api/auth/email/resend').then(() => setSent(true)).catch((e) => setError(messageOf(e)))}>Gửi lại email xác minh</button>}
    </div>
  );
}

function PasswordCard() {
  const [form, setForm] = useState({ currentPassword: '', newPassword: '' });
  const [error, setError] = useState<string | null>(null);
  const [done, setDone] = useState(false);
  const submit = (e: FormEvent) => {
    e.preventDefault();
    setError(null);
    setDone(false);
    api.post('/api/auth/password/change', form)
      .then(() => { setDone(true); setForm({ currentPassword: '', newPassword: '' }); })
      .catch((err) => setError(messageOf(err)));
  };
  return (
    <form className="card form" onSubmit={submit}>
      <h2>Đổi mật khẩu</h2>
      <label>Mật khẩu hiện tại<input type="password" autoComplete="current-password" required value={form.currentPassword}
                                     onChange={(e) => setForm({ ...form, currentPassword: e.target.value })} /></label>
      <label>Mật khẩu mới (≥ 8 ký tự, gồm chữ và số)<input type="password" autoComplete="new-password" minLength={8} maxLength={72} required
                                     value={form.newPassword} onChange={(e) => setForm({ ...form, newPassword: e.target.value })} /></label>
      <ErrorBox error={error} />
      {done && <div className="alert alert-success">Đã đổi mật khẩu. Các thiết bị khác đã bị đăng xuất.</div>}
      <button className="btn btn-primary">Đổi mật khẩu</button>
    </form>
  );
}

function MfaCard() {
  const { reload } = useAuth();
  const [status, setStatus] = useState<MfaStatus | null>(null);
  const [setup, setSetup] = useState<MfaSetup | null>(null);
  const [codes, setCodes] = useState<string[] | null>(null);
  const [password, setPassword] = useState('');
  const [code, setCode] = useState('');
  const [error, setError] = useState<string | null>(null);

  const load = useCallback(() => {
    api.get<MfaStatus>('/api/auth/mfa/status').then(setStatus).catch((e) => setError(messageOf(e)));
  }, []);
  useEffect(load, [load]);

  const run = (p: Promise<unknown>) => {
    setError(null);
    p.then(() => { setPassword(''); setCode(''); load(); }).catch((e) => { setCode(''); setError(messageOf(e)); });
  };
  const start = (e: FormEvent) => {
    e.preventDefault();
    run(api.post<MfaSetup>('/api/auth/mfa/setup', { password }).then(setSetup));
  };
  const enable = (e: FormEvent) => {
    e.preventDefault();
    run(api.post<{ codes: string[] }>('/api/auth/mfa/enable', { code }).then((r) => { setCodes(r.codes); setSetup(null); }));
  };
  const disable = (e: FormEvent) => {
    e.preventDefault();
    run(api.post('/api/auth/mfa/disable', { password, code }));
  };

  return (
    <div className="card">
      <h2>Xác thực 2 lớp</h2>
      <ErrorBox error={error} />
      {codes ? (
        <>
          <div className="alert alert-success">Đã bật xác thực 2 lớp.</div>
          <p>Lưu các mã khôi phục này ở nơi an toàn. Mỗi mã dùng được một lần khi mất điện thoại, và <strong>chỉ hiển thị lần này</strong>:</p>
          <pre className="recovery-codes">{codes.join('\n')}</pre>
          {/* Lấy token mới SAU khi người dùng đã lưu mã: nhân viên bắt buộc MFA sẽ rời trang này ngay khi có đủ quyền */}
          <button className="btn btn-primary" onClick={() => reload().then(() => setCodes(null)).catch((e) => setError(messageOf(e)))}>Tôi đã lưu các mã này</button>
        </>
      ) : setup ? (
        <form className="form" onSubmit={enable}>
          <p>Quét mã bằng Google Authenticator, Microsoft Authenticator…</p>
          <svg className="qr" viewBox={`0 0 ${setup.qrSize} ${setup.qrSize}`} role="img" aria-label="Mã QR thiết lập" shapeRendering="crispEdges">
            <rect width="100%" height="100%" fill="#fff" /><path d={setup.qrPath} fill="#000" />
          </svg>
          <p className="small">Hoặc nhập thủ công: <code>{setup.secret}</code></p>
          <label>Mã 6 số<input value={code} inputMode="numeric" autoComplete="one-time-code" onChange={(e) => setCode(e.target.value)} required /></label>
          <button className="btn btn-primary">Bật xác thực 2 lớp</button>
        </form>
      ) : status?.enabled ? (
        <>
          <p>Đang bật · còn {status.recoveryCodesLeft} mã khôi phục.</p>
          {!status.required && (
            <form className="form" onSubmit={disable}>
              <label>Mật khẩu<input type="password" value={password} onChange={(e) => setPassword(e.target.value)} required /></label>
              <label>Mã xác thực<input value={code} autoComplete="one-time-code" onChange={(e) => setCode(e.target.value)} required /></label>
              <button className="btn">Tắt xác thực 2 lớp</button>
            </form>
          )}
        </>
      ) : status && (
        <form className="form" onSubmit={start}>
          <p>Ngoài mật khẩu, mỗi lần đăng nhập cần thêm mã từ điện thoại – lộ mật khẩu cũng không vào được tài khoản.</p>
          <label>Nhập lại mật khẩu để bắt đầu<input type="password" autoComplete="current-password" value={password} onChange={(e) => setPassword(e.target.value)} required /></label>
          <button className="btn btn-primary">Thiết lập</button>
        </form>
      )}
    </div>
  );
}

function SessionsCard() {
  const [list, setList] = useState<LoginSession[]>([]);
  const [error, setError] = useState<string | null>(null);
  const load = useCallback(() => {
    api.get<LoginSession[]>('/api/auth/sessions').then(setList).catch((e) => setError(messageOf(e)));
  }, []);
  useEffect(load, [load]);
  const run = (p: Promise<unknown>) => p.then(load).catch((e) => setError(messageOf(e)));
  return (
    <div className="card">
      <h2>Thiết bị đang đăng nhập</h2>
      <ErrorBox error={error} />
      {list.map((s) => (
        <div key={s.id} className="address">
          <div>
            <strong>{s.current ? 'Thiết bị này' : s.ip ?? 'Không rõ địa chỉ'}</strong>
            <div className="small muted">{(s.userAgent ?? 'Không rõ trình duyệt').slice(0, 90)}</div>
            <div className="small muted">Đăng nhập {dateTime(s.createdAt)} · hoạt động {dateTime(s.lastUsedAt)}</div>
          </div>
          {!s.current && <button className="btn btn-ghost" onClick={() => run(api.del(`/api/auth/sessions/${s.id}`))}>Đăng xuất</button>}
        </div>
      ))}
      {list.length > 1 && <button className="btn" onClick={() => run(api.post('/api/auth/sessions/revoke-others'))}>Đăng xuất mọi thiết bị khác</button>}
    </div>
  );
}
