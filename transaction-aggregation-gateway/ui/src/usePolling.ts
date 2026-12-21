import { useEffect, useState } from 'react';
import { ApiError } from './api';

interface Polled<T> {
  data: T | undefined;
  error: ApiError | undefined;
  /** Loads again now, e.g. after an action. */
  refresh: () => void;
}

/**
 * Loads `load()` now and again every `intervalMs` while `keepPolling(data)` says so; stops when the page goes away.
 * `load` should be stable (useCallback), or every render starts over.
 */
export function usePolling<T>(load: () => Promise<T>, intervalMs: number, keepPolling: (data: T) => boolean): Polled<T> {
  const [data, setData] = useState<T>();
  const [error, setError] = useState<ApiError>();
  const [round, setRound] = useState(0);

  useEffect(() => {
    let stopped = false;
    let timer: ReturnType<typeof setTimeout> | undefined;
    const run = () => {
      load()
        .then((value) => {
          if (stopped) return;
          setData(value);
          setError(undefined);
          if (keepPolling(value)) {
            timer = setTimeout(run, intervalMs);
          }
        })
        .catch((reason: unknown) => {
          if (stopped) return;
          setError(reason instanceof ApiError ? reason : new ApiError(0, String(reason)));
          // Keep trying through passing errors (e.g. the gateway restarting).
          timer = setTimeout(run, intervalMs * 3);
        });
    };
    run();
    return () => {
      stopped = true;
      clearTimeout(timer);
    };
  }, [load, intervalMs, keepPolling, round]);

  return { data, error, refresh: () => setRound((r) => r + 1) };
}
