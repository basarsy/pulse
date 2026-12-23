import React, { useCallback, useEffect, useRef, useState } from 'react';
import { Client, type StompSubscription } from '@stomp/stompjs';
import { ensureFreshAccessToken, refreshSession } from '../api/client';
import { tokens } from '../api/tokens';
import { useAuth } from './auth';
import { LiveContext, type Listener } from './live';

function brokerUrl() {
  const scheme = window.location.protocol === 'https:' ? 'wss' : 'ws';
  // Spring's SockJS endpoint also serves a raw WebSocket at /websocket.
  return `${scheme}://${window.location.host}/ws-pulse/websocket`;
}

interface Registration {
  destination: string;
  listener: Listener;
  stomp?: StompSubscription;
}

/**
 * One shared STOMP connection for the signed-in user. The access token is sent on CONNECT (the
 * server authorises every subscription); if the server rejects it, the session is refreshed and
 * the client reconnects with the new token.
 */
export const LiveProvider: React.FC<{ children: React.ReactNode }> = ({ children }) => {
  // Keyed on the user, not just "signed in": the server authorises subscriptions by the token sent
  // on CONNECT, so a connection opened as one user must close when another signs in (e.g. in another tab).
  const userId = useAuth().user?.id;
  const [connected, setConnected] = useState(false);
  const clientRef = useRef<Client | null>(null);
  const registrations = useRef(new Map<number, Registration>());
  const nextId = useRef(0);

  useEffect(() => {
    if (!userId) {
      return;
    }

    const attach = (client: Client, registration: Registration) => {
      registration.stomp = client.subscribe(registration.destination, message => {
        try {
          registration.listener(JSON.parse(message.body));
        } catch {
          // ignore malformed payloads
        }
      });
    };

    const client = new Client({
      brokerURL: brokerUrl(),
      reconnectDelay: 5000,
      // The server's heartbeats, due every 10 s, can be nearly 20 s apart when an update goes out
      // just after one was due. The default of 2 would sometimes drop a healthy connection.
      heartbeatToleranceMultiplier: 3,
      beforeConnect: async () => {
        // The server closes the socket when the access token expires; reconnect with a fresh one.
        // If the session is over (refresh refused), it has been ended: stop reconnecting.
        if (!(await ensureFreshAccessToken())) {
          void client.deactivate();
          return;
        }
        client.connectHeaders = { Authorization: `Bearer ${tokens.access() ?? ''}` };
      },
      onConnect: () => {
        setConnected(true);
        registrations.current.forEach(registration => attach(client, registration));
      },
      onStompError: () => {
        // Most likely an expired access token on CONNECT; refresh before the automatic reconnect.
        void refreshSession();
      },
      onWebSocketClose: () => setConnected(false),
    });

    clientRef.current = client;
    client.activate();
    return () => {
      clientRef.current = null;
      setConnected(false);
      void client.deactivate();
    };
  }, [userId]);

  const subscribe = useCallback((destination: string, listener: Listener) => {
    const id = nextId.current++;
    const registration: Registration = { destination, listener };
    registrations.current.set(id, registration);
    const client = clientRef.current;
    if (client?.connected) {
      registration.stomp = client.subscribe(destination, message => {
        try {
          registration.listener(JSON.parse(message.body));
        } catch {
          // ignore malformed payloads
        }
      });
    }
    return () => {
      registrations.current.delete(id);
      if (clientRef.current?.connected) {
        registration.stomp?.unsubscribe();
      }
    };
  }, []);

  return <LiveContext.Provider value={{ connected, subscribe }}>{children}</LiveContext.Provider>;
};
