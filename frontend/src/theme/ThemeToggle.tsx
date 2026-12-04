import { ThemeMode, useTheme } from './ThemeContext';

const OPTIONS: { mode: ThemeMode; icon: string; label: string }[] = [
  { mode: 'light', icon: '☀️', label: 'Giao diện sáng' },
  { mode: 'dark', icon: '🌙', label: 'Giao diện tối' },
  { mode: 'system', icon: '🖥️', label: 'Theo hệ thống' },
];

/** Chọn chủ đề: sáng / tối / theo cài đặt của hệ điều hành. */
export default function ThemeToggle() {
  const { mode, setMode } = useTheme();
  return (
    <div className="theme-toggle" role="radiogroup" aria-label="Chủ đề giao diện">
      {OPTIONS.map((o) => (
        <button key={o.mode} type="button" role="radio" aria-checked={mode === o.mode} title={o.label} aria-label={o.label}
                className={mode === o.mode ? 'on' : ''} onClick={() => setMode(o.mode)}>
          <span aria-hidden="true">{o.icon}</span>
        </button>
      ))}
    </div>
  );
}
