import { CSSProperties, useMemo } from 'react';
import { useTheme } from './ThemeContext';

/** Số giả ngẫu nhiên có hạt giống: sao luôn ở cùng vị trí giữa các lần tải trang. */
function rng(seed: number) {
  return () => {
    seed = (seed * 1664525 + 1013904223) % 4294967296;
    return seed / 4294967296;
  };
}

/** Một lớp sao = một phần tử 1px với rất nhiều box-shadow → chỉ tốn 1 lớp vẽ, nhấp nháy bằng opacity (rẻ). */
function starLayer(count: number, seed: number, color: string) {
  const r = rng(seed);
  return Array.from({ length: count }, () => `${(r() * 100).toFixed(2)}vw ${(r() * 100).toFixed(2)}vh ${color}`).join(',');
}

/**
 * Nền động phía sau toàn bộ trang:
 * - Sáng: bầu trời buổi sáng ấm, mặt trời có tia sáng xoay chậm, vệt nắng, mây trôi và đốm nắng lơ lửng.
 * - Tối: bầu trời đêm, ba lớp sao nhấp nháy, trăng lưỡi liềm, sao băng thỉnh thoảng bay qua.
 * Chỉ dùng transform / opacity (GPU), không chặn chuột; người dùng bật "giảm chuyển động" thì nền đứng yên.
 */
export default function SkyBackground() {
  const { theme } = useTheme();
  const stars = useMemo(() => ({
    small: starLayer(180, 7, 'rgba(255,255,255,0.75)'),
    medium: starLayer(60, 42, 'rgba(219,228,255,0.9)'),
    large: starLayer(18, 99, 'rgba(255,244,214,1)'),
  }), []);

  if (theme === 'light') {
    return (
      <div className="sky sky-day" aria-hidden="true">
        <div className="sun-rays" />
        <div className="sun-beams"><span /><span /><span /></div>
        <div className="sun" />
        <div className="cloud c1" />
        <div className="cloud c2" />
        <div className="cloud c3" />
        <div className="motes">
          {Array.from({ length: 14 }, (_, i) => <span key={i} style={{ '--i': i } as CSSProperties} />)}
        </div>
      </div>
    );
  }
  return (
    <div className="sky sky-night" aria-hidden="true">
      <div className="nebula" />
      <div className="stars s1" style={{ boxShadow: stars.small }} />
      <div className="stars s2" style={{ boxShadow: stars.medium }} />
      <div className="stars s3" style={{ boxShadow: stars.large }} />
      <div className="moon" />
      <div className="shooting-star one" />
      <div className="shooting-star two" />
    </div>
  );
}
