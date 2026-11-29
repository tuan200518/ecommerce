import { useEffect, useRef, useState } from 'react';
import { streamUrl } from '../api/client';

type Handlers = Record<string, (data: any) => void>;

/**
 * Kết nối Server-Sent Events qua API Gateway.
 * <p>
 * EventSource tự nối lại khi rớt mạng nhưng luôn dùng URL cũ; Gateway cắt luồng khi access token hết hạn nên lần nối
 * lại đó nhận 401 và EventSource dừng hẳn (CLOSED). Khi ấy hook tự mở kết nối mới với token mới.
 */
export function useEventSource(path: string | null, handlers: Handlers): 'connecting' | 'open' | 'closed' {
  const [status, setStatus] = useState<'connecting' | 'open' | 'closed'>('closed');
  const handlersRef = useRef(handlers);
  handlersRef.current = handlers;

  useEffect(() => {
    if (!path) {
      setStatus('closed');
      return;
    }
    let disposed = false;
    let source: EventSource | null = null;
    let timer: number | undefined;
    let failures = 0;

    const open = async () => {
      setStatus('connecting');
      const url = await streamUrl(path);
      if (disposed) return;
      source = new EventSource(url);
      source.onopen = () => { failures = 0; setStatus('open'); };
      source.onerror = () => {
        if (source?.readyState !== EventSource.CLOSED) {
          setStatus('connecting');
          return;
        }
        setStatus('closed');
        failures += 1;
        timer = window.setTimeout(open, Math.min(30_000, 1_000 * 2 ** Math.min(failures, 5)));
      };
      Object.keys(handlersRef.current).forEach((name) => {
        source!.addEventListener(name, ((e: MessageEvent) => {
          let data: unknown = e.data;
          try {
            data = JSON.parse(e.data);
          } catch {
            /* không phải JSON */
          }
          handlersRef.current[name]?.(data);
        }) as EventListener);
      });
    };
    open();

    return () => {
      disposed = true;
      window.clearTimeout(timer);
      source?.close();
    };
  }, [path]);

  return status;
}
