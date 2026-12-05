import React, { useState, useCallback } from 'react';
import Toast, { ToastStack } from '../components/Toast';
import { randomUUID } from '../utils/uuid';
import { useAuth } from './auth';
import { NotificationContext, type Notification } from './notifications';

/** Admins are notified of every command in the fleet: keep a bounded history, newest first. */
const MAX_NOTIFICATIONS = 50;

export const NotificationProvider: React.FC<{children: React.ReactNode}> = ({ children }) => {
  const [notifications, setNotifications] = useState<Notification[]>([]);

  // Notifications belong to the user who received them: the next user to sign in on this tab
  // must not see them. Reset during render when the user changes (React's pattern for state that
  // depends on a changed value), so the old list is never shown to the new user.
  const userId = useAuth().user?.id;
  const [owner, setOwner] = useState(userId);
  if (owner !== userId) {
    setOwner(userId);
    setNotifications([]);
  }

  const addNotification = useCallback((message: string, type: Notification['type'] = 'info') => {
    const newNotif: Notification = {
      id: randomUUID(),
      message,
      type,
      timestamp: new Date(),
      read: false
    };
    setNotifications(prev => [newNotif, ...prev].slice(0, MAX_NOTIFICATIONS));
  }, []);

  const markAsRead = (id: string) => {
    setNotifications(prev => prev.map(n => n.id === id ? { ...n, read: true } : n));
  };

  const markAllAsRead = () => {
    setNotifications(prev => prev.map(n => ({ ...n, read: true })));
  };

  const unreadCount = notifications.filter(n => !n.read).length;

  return (
    <NotificationContext.Provider value={{ notifications, unreadCount, addNotification, markAsRead, markAllAsRead }}>
      {children}
      <ToastStack>
        {notifications.filter(n => !n.read).slice(0, 3).map(n => (
          <Toast key={n.id} notification={n} onClose={() => markAsRead(n.id)} />
        ))}
      </ToastStack>
    </NotificationContext.Provider>
  );
};
