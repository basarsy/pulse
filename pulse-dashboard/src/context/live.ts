import { createContext, useContext, useEffect, useRef } from 'react';

export type Listener = (body: unknown) => void;

export interface LiveContextType {
  connected: boolean;
  /** Subscribes to a STOMP topic; returns an unsubscribe function. Survives reconnects. */
  subscribe: (destination: string, listener: Listener) => () => void;
}

export const LiveContext = createContext<LiveContextType>({ connected: false, subscribe: () => () => {} });

export const useLive = () => useContext(LiveContext);

/**
 * Subscribes to {@code destination} while mounted (no-op when it is null). Updates sent while the
 * connection is down are never sent again, so {@code catchUp} runs each time it comes (back) up:
 * pages pass a reload of what the topic updates.
 */
export function useTopic<T>(destination: string | null, onMessage: (body: T) => void, catchUp?: () => void) {
  const { connected, subscribe } = useLive();
  const handler = useRef(onMessage);
  handler.current = onMessage;

  useEffect(() => {
    if (!destination) {
      return;
    }
    return subscribe(destination, body => handler.current(body as T));
  }, [destination, subscribe]);

  const onConnect = useRef(catchUp);
  onConnect.current = catchUp;
  const wasConnected = useRef(connected);
  useEffect(() => {
    if (connected && !wasConnected.current) {
      onConnect.current?.();
    }
    wasConnected.current = connected;
  }, [connected]);
}
