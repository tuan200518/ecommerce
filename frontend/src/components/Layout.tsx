import { useEffect, useState } from 'react';
import { NavLink, Outlet, useLocation, useNavigate } from 'react-router-dom';
import { useAuth } from '../auth/AuthContext';
import NotificationBell from './NotificationBell';
import { ROLE_LABEL } from '../utils/format';
import SkyBackground from '../theme/SkyBackground';
import ThemeToggle from '../theme/ThemeToggle';

const GRAFANA_URL = (import.meta.env.VITE_GRAFANA_URL as string | undefined) ?? 'http://localhost:3001';

export function ShopLayout() {
  const { user, logout, isStaff } = useAuth();
  const navigate = useNavigate();
  const location = useLocation();
  const [menuOpen, setMenuOpen] = useState(false);

  // Đóng menu (màn hình nhỏ) khi chuyển trang
  useEffect(() => setMenuOpen(false), [location.pathname]);

  return (
    <div className="app">
      <SkyBackground />
      <a className="skip-link" href="#main">Bỏ qua tới nội dung</a>
      <header className={`topbar ${menuOpen ? 'open' : ''}`}>
        <div className="container topbar-inner">
          <NavLink to="/" className="brand"><span className="brand-mark" aria-hidden="true">⚡</span><span className="brand-text">ShopStream</span></NavLink>
          <nav className="nav" id="main-nav" aria-label="Điều hướng chính">
            <NavLink to="/" end>Sản phẩm</NavLink>
            <NavLink to="/deals">🔥 Khuyến mãi</NavLink>
            {user && <NavLink to="/cart">Giỏ hàng</NavLink>}
            {user && <NavLink to="/orders">Đơn hàng</NavLink>}
            {user && !isStaff && <NavLink to="/loyalty">Thành viên</NavLink>}
            {user && !isStaff && <NavLink to="/support">Hỗ trợ</NavLink>}
            {isStaff && <NavLink to="/admin">Quản trị</NavLink>}
          </nav>
          <div className="nav-right">
            <ThemeToggle />
            {user && <NotificationBell />}
            <div className="account">
              {user ? (
                <>
                  <NavLink to="/profile" className="user-chip">
                    {user.fullName}
                    <span className="muted tiny">{user.roles.map((r) => ROLE_LABEL[r] ?? r).join(', ')}</span>
                  </NavLink>
                  <NavLink to="/security" className="btn btn-ghost" title="Mật khẩu, xác thực 2 lớp, thiết bị">🔒{!user.emailVerified && ' ⚠️'}</NavLink>
                  <button className="btn btn-ghost" onClick={() => { logout(); navigate('/'); }}>Đăng xuất</button>
                </>
              ) : (
                <>
                  <NavLink to="/login" className="btn btn-ghost">Đăng nhập</NavLink>
                  <NavLink to="/register" className="btn btn-primary">Đăng ký</NavLink>
                </>
              )}
            </div>
            <button type="button" className="btn btn-ghost menu-btn" aria-expanded={menuOpen} aria-controls="main-nav"
                    aria-label={menuOpen ? 'Đóng menu' : 'Mở menu'} onClick={() => setMenuOpen((v) => !v)}>
              <span className={`burger ${menuOpen ? 'x' : ''}`} aria-hidden="true"><i /><i /><i /></span>
            </button>
          </div>
        </div>
      </header>
      <main className="container main" id="main">
        <Outlet />
      </main>
      <footer className="footer">
        Real-time E-commerce Analytics Platform · Spring Boot · Apache Kafka · Kafka Streams · React
      </footer>
    </div>
  );
}

export function AdminLayout() {
  const { hasRole } = useAuth();
  const links: { to: string; label: string; roles: string[] }[] = [
    { to: '/admin', label: '📊 Dashboard', roles: ['ADMIN', 'ANALYST', 'PRODUCT_MANAGER', 'WAREHOUSE_MANAGER', 'SUPPORT_AGENT'] },
    { to: '/admin/support', label: '🎧 Hỗ trợ khách hàng', roles: ['ADMIN', 'SUPPORT_AGENT', 'ANALYST'] },
    { to: '/admin/orders', label: '🧾 Đơn hàng', roles: ['ADMIN', 'WAREHOUSE_MANAGER', 'ANALYST'] },
    { to: '/admin/shipments', label: '🚚 Vận chuyển', roles: ['ADMIN', 'WAREHOUSE_MANAGER', 'ANALYST'] },
    { to: '/admin/fraud', label: '🛡️ Rủi ro & gian lận', roles: ['ADMIN', 'ANALYST'] },
    { to: '/admin/products', label: '📦 Sản phẩm', roles: ['ADMIN', 'PRODUCT_MANAGER'] },
    { to: '/admin/reviews', label: '⭐ Đánh giá & hỏi đáp', roles: ['ADMIN', 'PRODUCT_MANAGER'] },
    { to: '/admin/promotions', label: '🎁 Khuyến mãi', roles: ['ADMIN', 'PRODUCT_MANAGER', 'ANALYST'] },
    { to: '/admin/recommendations', label: '🧠 Gợi ý sản phẩm', roles: ['ADMIN', 'PRODUCT_MANAGER', 'ANALYST'] },
    { to: '/admin/inventory', label: '🏬 Kho hàng', roles: ['ADMIN', 'WAREHOUSE_MANAGER', 'PRODUCT_MANAGER', 'ANALYST'] },
    { to: '/admin/payments', label: '💳 Thanh toán', roles: ['ADMIN', 'ANALYST'] },
    { to: '/admin/reports', label: '📈 Báo cáo', roles: ['ADMIN', 'ANALYST'] },
    { to: '/admin/users', label: '👥 Tài khoản', roles: ['ADMIN'] },
    { to: '/admin/audit', label: '🔐 Nhật ký kiểm toán', roles: ['ADMIN'] },
    { to: '/admin/alerts', label: '🚨 Cảnh báo hệ thống', roles: ['ADMIN'] },
    { to: '/admin/simulator', label: '🤖 Khách hàng ảo', roles: ['ADMIN'] },
  ];
  return (
    <div className="admin">
      <aside className="sidebar" aria-label="Chức năng quản trị">
        {links.filter((l) => hasRole(...l.roles)).map((l) => (
          <NavLink key={l.to} to={l.to} end={l.to === '/admin'}>{l.label}</NavLink>
        ))}
        {hasRole('ADMIN', 'ANALYST') && (
          // Grafana chạy riêng (cổng 3001), đăng nhập bằng tài khoản Grafana
          <a href={GRAFANA_URL} target="_blank" rel="noreferrer">📡 Giám sát (Grafana) ↗</a>
        )}
      </aside>
      <section className="admin-content">
        <Outlet />
      </section>
    </div>
  );
}
