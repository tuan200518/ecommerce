import { useEffect, useRef } from 'react';
import * as echarts from 'echarts';
import { useTheme } from '../theme/ThemeContext';

interface Props {
  option: echarts.EChartsOption;
  height?: number;
}

/** Màu chữ, trục, lưới, chú thích theo chủ đề sáng / tối (màu của từng chuỗi dữ liệu do trang tự đặt). */
function chartTheme(text: string, muted: string, line: string, tooltipBg: string) {
  const axis = {
    axisLine: { lineStyle: { color: line } },
    axisTick: { lineStyle: { color: line } },
    axisLabel: { color: muted },
    splitLine: { lineStyle: { color: line, type: 'dashed' } },
    nameTextStyle: { color: muted },
  };
  return {
    backgroundColor: 'transparent',
    textStyle: { color: text },
    title: { textStyle: { color: text }, subtextStyle: { color: muted } },
    legend: { textStyle: { color: text } },
    tooltip: { backgroundColor: tooltipBg, borderColor: line, textStyle: { color: text } },
    categoryAxis: axis,
    valueAxis: axis,
    timeAxis: axis,
    // Nhãn số trên cột / quạt: bỏ viền chữ mặc định (nhòe trên nền tối), dùng màu chữ của chủ đề
    bar: { label: { color: text, textBorderWidth: 0 } },
    line: { label: { color: text, textBorderWidth: 0 } },
    pie: { itemStyle: { borderColor: tooltipBg }, label: { color: text, textBorderWidth: 0 } },
  };
}

echarts.registerTheme('shop-light', chartTheme('#2a170b', '#85634a', '#f1d9bd', '#fffcf7'));
echarts.registerTheme('shop-dark', chartTheme('#e9ecff', '#9ba4cc', '#283258', '#11172e'));

/** Wrapper nhỏ cho Apache ECharts: tự resize, đổi màu theo chủ đề, cập nhật option mà không vẽ lại toàn bộ. */
export default function EChart({ option, height = 280 }: Props) {
  const ref = useRef<HTMLDivElement>(null);
  const chartRef = useRef<echarts.ECharts | null>(null);
  const optionRef = useRef(option);
  optionRef.current = option;
  const { theme } = useTheme();

  // ECharts không đổi theme sau khi tạo → tạo lại biểu đồ khi đổi sáng / tối
  useEffect(() => {
    if (!ref.current) return;
    const chart = echarts.init(ref.current, theme === 'dark' ? 'shop-dark' : 'shop-light', { renderer: 'canvas' });
    chartRef.current = chart;
    chart.setOption(optionRef.current);
    const observer = new ResizeObserver(() => chart.resize());
    observer.observe(ref.current);
    return () => {
      observer.disconnect();
      chart.dispose();
      chartRef.current = null;
    };
  }, [theme]);

  useEffect(() => {
    chartRef.current?.setOption(option, { notMerge: false, lazyUpdate: true });
  }, [option]);

  return <div ref={ref} style={{ width: '100%', height }} />;
}
