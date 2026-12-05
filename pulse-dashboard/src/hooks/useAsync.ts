import { useCallback, useEffect, useRef, useState } from 'react';

interface AsyncState<T> {
  data: T | undefined;
  error: string | null;
  loading: boolean;
  reload: () => void;
  setData: React.Dispatch<React.SetStateAction<T | undefined>>;
}

interface AsyncOptions<T> {
  /** Refresh every this many milliseconds (for state that is not pushed over WebSocket). */
  pollMs?: number;
  /**
   * Combines a load with what is shown, instead of replacing it. Pages that also receive live
   * updates pass a version-aware merge (utils/versions), so a load that read the database before
   * an update was committed can't overwrite that update when it resolves after it.
   */
  merge?: (shown: T | undefined, loaded: T) => T;
}

function sameDeps(a: unknown[], b: unknown[]): boolean {
  return a.length === b.length && a.every((value, i) => Object.is(value, b[i]));
}

/**
 * Loads data on mount and whenever {@code deps} change. A load started for earlier deps is ignored
 * when it resolves (e.g. vehicle A's slow load after navigating to vehicle B), and the earlier
 * deps' data is not shown while the new load runs.
 */
export function useAsync<T>(load: () => Promise<T>, deps: unknown[], options: AsyncOptions<T> = {}): AsyncState<T> {
  const { pollMs } = options;
  const [data, setData] = useState<T>();
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const loader = useRef(load);
  loader.current = load;
  const merger = useRef(options.merge);
  merger.current = options.merge;
  // Bumped whenever deps change (and on unmount); a load only applies if it is still current.
  const generation = useRef(0);

  // New deps: drop the old data during render, so it is never painted under the new deps.
  const [shownDeps, setShownDeps] = useState(deps);
  if (!sameDeps(shownDeps, deps)) {
    setShownDeps(deps);
    setData(undefined);
    setError(null);
    setLoading(true);
  }

  const reload = useCallback(() => {
    const started = generation.current;
    const current = () => started === generation.current;
    loader.current()
      .then(result => {
        if (!current()) {
          return;
        }
        const merge = merger.current;
        setData(shown => (merge ? merge(shown, result) : result));
        setError(null);
      })
      .catch((e: Error) => {
        if (current()) {
          setError(e.message);
        }
      })
      .finally(() => {
        if (current()) {
          setLoading(false);
        }
      });
  }, []);

  useEffect(() => {
    setLoading(true);
    reload();
    const timer = pollMs ? window.setInterval(reload, pollMs) : undefined;
    return () => {
      generation.current += 1;
      window.clearInterval(timer);
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [...deps, pollMs]);

  return { data, error, loading, reload, setData };
}
