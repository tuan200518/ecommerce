import { FormEvent, useEffect, useState } from 'react';
import { Link, useLocation, useNavigate, useSearchParams } from 'react-router-dom';
import { useAuth, STAFF_ROLES } from '../../auth/AuthContext';
import { api, ApiError } from '../../api/client';
import { ErrorBox } from '../../components/Common';

const DEMO_ACCOUNTS = [
  ['customer@shop.local', 'Customer@123', 'Khách hàng'],
  ['admin@shop.local', 'Admin@123', 'Quản trị'],
  ['pm@shop.local', 'Manager@123', 'QL sản phẩm'],
  ['warehouse@shop.local', 'Manager@123', 'QL kho'],
  ['analyst@shop.local', 'Analyst@123', 'Phân tích'],
];

/** Nút điền sẵn tài khoản demo; tắt khi triển khai thật bằng VITE_DEMO_ACCOUNTS=false lúc build. */
const SHOW_DEMO = import.meta.env.VITE_DEMO_ACCOUNTS !== 'false';
const PASSWORD_HINT = 'Mật khẩu (≥ 8 ký tự, gồm chữ và số)';

const messageOf = (err: unknown, fallback: string) =>
  err instanceof ApiError ? (err.errors ? Object.values(err.errors).join('. ') : err.message) : fallback;

/** Token trong email nằm sau dấu # (không gửi lên máy chủ, không vào access log); đọc xong thì xóa khỏi thanh địa chỉ. */
function useHashToken(): string {
  const [token] = useState(() => new URLSearchParams(window.location.hash.slice(1)).get('token') ?? '');
  useEffect(() => window.history.replaceState(null, '', window.location.pathname), []);
  return token;
}

export function LoginPage() {
  const { login, loginMfa } = useAuth();
  const [mfaToken, setMfaToken] = useState<string | null>(null);
  const [code, setCode] = useState('');
  const navigate = useNavigate();
  const location = useLocation();
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError(null);
    try {
      let user;
      if (mfaToken) {
        user = await loginMfa(mfaToken, code);
      } else {
        const res = await login(email, password);
        if ('mfaToken' in res) {
          setMfaToken(res.mfaToken);
          return;
        }
        user = res.user;
      }
      const from = (location.state as { from?: string } | null)?.from;
      navigate(from ?? (user.roles.some((r) => STAFF_ROLES.includes(r)) ? '/admin' : '/'));
    } catch (err) {
      setError(messageOf(err, 'Không thể đăng nhập'));
      setCode('');
      // Thử thách hết hạn hoặc tài khoản bị khóa → quay lại bước mật khẩu
      if (mfaToken && err instanceof ApiError && (err.status === 401 || err.status === 423)) setMfaToken(null);
    } finally {
      setBusy(false);
    }
  };

  if (mfaToken) {
    return (
      <div className="auth-card card">
        <h2>Xác thực 2 lớp</h2>
        <form onSubmit={submit} className="form">
          <label>Mã 6 số trong ứng dụng xác thực, hoặc một mã khôi phục
            <input value={code} onChange={(e) => setCode(e.target.value)} autoFocus autoComplete="one-time-code" required />
          </label>
          <ErrorBox error={error} />
          <button className="btn btn-primary" disabled={busy}>{busy ? 'Đang kiểm tra…' : 'Xác nhận'}</button>
          <button type="button" className="btn btn-ghost" onClick={() => { setMfaToken(null); setCode(''); setError(null); }}>Quay lại</button>
        </form>
      </div>
    );
  }

  return (
    <div className="auth-card card">
      <h2>Đăng nhập</h2>
      <form onSubmit={submit} className="form">
        <label>Email<input type="email" value={email} onChange={(e) => setEmail(e.target.value)} required /></label>
        <label>Mật khẩu<input type="password" value={password} onChange={(e) => setPassword(e.target.value)} required /></label>
        <ErrorBox error={error} />
        <button className="btn btn-primary" disabled={busy}>{busy ? 'Đang đăng nhập…' : 'Đăng nhập'}</button>
      </form>
      <p className="muted small"><Link to="/forgot-password">Quên mật khẩu?</Link> · Chưa có tài khoản? <Link to="/register">Đăng ký</Link></p>
      {SHOW_DEMO && <div className="demo-accounts">
        <div className="muted small">Tài khoản demo (bấm để điền):</div>
        {DEMO_ACCOUNTS.map(([em, pw, label]) => (
          <button key={em} type="button" className="chip" onClick={() => { setEmail(em); setPassword(pw); }}>
            {label}: {em}
          </button>
        ))}
      </div>}
    </div>
  );
}

export function RegisterPage() {
  const { register } = useAuth();
  const navigate = useNavigate();
  const [params] = useSearchParams();
  const [form, setForm] = useState({ fullName: '', email: '', password: '', referralCode: params.get('ref') ?? '' });
  const [referral, setReferral] = useState<{ valid: boolean; message: string } | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  // Kiểm tra mã giới thiệu (Loyalty Service) khi người dùng ngừng gõ
  useEffect(() => {
    const code = form.referralCode.trim();
    if (!code) {
      setReferral(null);
      return;
    }
    const t = window.setTimeout(() => {
      api.get<{ valid: boolean; message: string }>(`/api/loyalty/referrals/${encodeURIComponent(code)}`)
        .then(setReferral)
        .catch(() => setReferral(null));
    }, 400);
    return () => window.clearTimeout(t);
  }, [form.referralCode]);

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError(null);
    try {
      await register(form.email, form.password, form.fullName, form.referralCode.trim());
      navigate('/');
    } catch (err) {
      setError(messageOf(err, 'Không thể đăng ký'));
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="auth-card card">
      <h2>Tạo tài khoản</h2>
      <form onSubmit={submit} className="form">
        <label>Họ tên<input value={form.fullName} onChange={(e) => setForm({ ...form, fullName: e.target.value })} required /></label>
        <label>Email<input type="email" value={form.email} onChange={(e) => setForm({ ...form, email: e.target.value })} required /></label>
        <label>{PASSWORD_HINT}<input type="password" minLength={8} maxLength={72} autoComplete="new-password" value={form.password} onChange={(e) => setForm({ ...form, password: e.target.value })} required /></label>
        <label>Mã giới thiệu (không bắt buộc)
          <input value={form.referralCode} maxLength={32} placeholder="VD: SHOPAB12CD"
                 onChange={(e) => setForm({ ...form, referralCode: e.target.value.toUpperCase() })} />
          {referral && <span className={`small ${referral.valid ? 'text-good' : 'text-bad'}`}>{referral.message}</span>}
        </label>
        <ErrorBox error={error} />
        <button className="btn btn-primary" disabled={busy}>{busy ? 'Đang tạo…' : 'Đăng ký'}</button>
      </form>
      <p className="muted small">Đã có tài khoản? <Link to="/login">Đăng nhập</Link></p>
    </div>
  );
}

export function ForgotPasswordPage() {
  const [email, setEmail] = useState('');
  const [sent, setSent] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const submit = (e: FormEvent) => {
    e.preventDefault();
    setError(null);
    api.post('/api/auth/password/forgot', { email }).then(() => setSent(true))
      .catch((err) => setError(messageOf(err, 'Không gửi được yêu cầu')));
  };

  return (
    <div className="auth-card card">
      <h2>Quên mật khẩu</h2>
      {sent ? (
        <div className="alert alert-success">Nếu email này có tài khoản, liên kết đặt lại mật khẩu đã được gửi. Hãy kiểm tra hộp thư.</div>
      ) : (
        <form onSubmit={submit} className="form">
          <label>Email<input type="email" value={email} onChange={(e) => setEmail(e.target.value)} required /></label>
          <ErrorBox error={error} />
          <button className="btn btn-primary">Gửi liên kết đặt lại</button>
        </form>
      )}
      <p className="muted small"><Link to="/login">Quay lại đăng nhập</Link></p>
    </div>
  );
}

export function ResetPasswordPage() {
  const token = useHashToken();
  const [password, setPassword] = useState('');
  const [done, setDone] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const submit = (e: FormEvent) => {
    e.preventDefault();
    setError(null);
    api.post('/api/auth/password/reset', { token, password }).then(() => setDone(true))
      .catch((err) => setError(messageOf(err, 'Không đặt lại được mật khẩu')));
  };

  return (
    <div className="auth-card card">
      <h2>Đặt lại mật khẩu</h2>
      {done ? (
        <div className="alert alert-success">Đã đổi mật khẩu và đăng xuất mọi thiết bị. <Link to="/login">Đăng nhập</Link></div>
      ) : !token ? (
        <div className="alert alert-error">Liên kết không hợp lệ. <Link to="/forgot-password">Yêu cầu liên kết mới</Link></div>
      ) : (
        <form onSubmit={submit} className="form">
          <label>{PASSWORD_HINT}<input type="password" minLength={8} maxLength={72} autoComplete="new-password" value={password}
                                       onChange={(e) => setPassword(e.target.value)} required /></label>
          <ErrorBox error={error} />
          <button className="btn btn-primary">Đổi mật khẩu</button>
        </form>
      )}
    </div>
  );
}

export function VerifyEmailPage() {
  const token = useHashToken();
  const { reload } = useAuth();
  const [state, setState] = useState<'idle' | 'done'>('idle');
  const [error, setError] = useState<string | null>(null);

  // Bấm nút mới xác minh: trình quét link của hộp thư mở trang sẽ không dùng mất token
  const verify = () => {
    setError(null);
    api.post('/api/auth/email/verify', { token })
      .then(() => { setState('done'); reload().catch(() => undefined); })
      .catch((err) => setError(messageOf(err, 'Không xác minh được')));
  };

  return (
    <div className="auth-card card">
      <h2>Xác minh email</h2>
      {state === 'done'
        ? <div className="alert alert-success">Email đã được xác minh. <Link to="/">Về trang chủ</Link></div>
        : <><ErrorBox error={error} /><button className="btn btn-primary" disabled={!token} onClick={verify}>Xác minh địa chỉ email này</button></>}
    </div>
  );
}
