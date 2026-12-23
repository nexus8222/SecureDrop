import React, { createContext, useContext, useEffect, useRef, useState, useCallback } from 'react';
import { api } from './api';
import { FloatingNotification, FriendContact, OnlineDevice, P2PFileOffer, PipeOffer } from './types';

type WSEventHandler = (data: any) => void;

interface WSContextValue {
  status: 'connected' | 'connecting' | 'disconnected';
  clientId: string | null;
  myUserId: string | null;
  onlineDevices: OnlineDevice[];
  refreshOnlineDevices: () => Promise<void>;
  friends: FriendContact[];
  incomingFriendRequests: FriendContact[];
  outgoingFriendRequests: FriendContact[];
  refreshFriends: () => Promise<void>;
  notifications: FloatingNotification[];
  dismissNotification: (id: string) => void;
  send: (msg: Record<string, any>) => boolean;
  subscribe: (handler: WSEventHandler) => () => void;
  incomingP2POffer: P2PFileOffer | null;
  clearIncomingP2POffer: () => void;
  incomingPipeOffer: PipeOffer | null;
  clearIncomingPipeOffer: () => void;
  incomingClipBanner: { from: string; text: string } | null;
  dismissClipBanner: () => void;
  turboIncoming: {
    transfer_id: string;
    filename: string;
    sender_name: string;
    percent: number;
    speed_bps: number;
    saved_path?: string;
    done?: boolean;
  } | null;
  dismissTurboBanner: () => void;
}

const WSContext = createContext<WSContextValue | null>(null);

function playRingChime() {
  try {
    const AudioCtx = window.AudioContext || (window as any).webkitAudioContext;
    if (!AudioCtx) return;
    const ctx = new AudioCtx();
    [523.25, 659.25, 783.99, 1046.5].forEach((freq, i) => {
      const osc = ctx.createOscillator();
      const gain = ctx.createGain();
      osc.type = 'sine';
      osc.frequency.value = freq;
      gain.gain.setValueAtTime(0.18, ctx.currentTime + i * 0.14);
      gain.gain.exponentialRampToValueAtTime(0.001, ctx.currentTime + i * 0.14 + 0.35);
      osc.connect(gain);
      gain.connect(ctx.destination);
      osc.start(ctx.currentTime + i * 0.14);
      osc.stop(ctx.currentTime + i * 0.14 + 0.38);
    });
  } catch {}
}

function triggerDesktopNotification(title: string, body: string) {
  try {
    if (typeof window === 'undefined' || !('Notification' in window)) return;
    if (Notification.permission === 'granted' && document.hidden) {
      new Notification(title, { body, icon: '/favicon.svg' });
    }
  } catch {}
}

export const WSProvider: React.FC<{ children: React.ReactNode }> = ({ children }) => {
  const [status, setStatus] = useState<'connected' | 'connecting' | 'disconnected'>('connecting');
  const [clientId, setClientId] = useState<string | null>(null);
  const [myUserId, setMyUserId] = useState<string | null>(null);
  const [onlineDevices, setOnlineDevices] = useState<OnlineDevice[]>([]);
  const [friends, setFriends] = useState<FriendContact[]>([]);
  const [incomingFriendRequests, setIncomingFriendRequests] = useState<FriendContact[]>([]);
  const [outgoingFriendRequests, setOutgoingFriendRequests] = useState<FriendContact[]>([]);
  const [notifications, setNotifications] = useState<FloatingNotification[]>([]);
  const [incomingP2POffer, setIncomingP2POffer] = useState<P2PFileOffer | null>(null);
  const [incomingPipeOffer, setIncomingPipeOffer] = useState<PipeOffer | null>(null);
  const [incomingClipBanner, setIncomingClipBanner] = useState<{ from: string; text: string } | null>(null);
  const [turboIncoming, setTurboIncoming] = useState<WSContextValue['turboIncoming']>(null);

  const wsRef = useRef<WebSocket | null>(null);
  const clientIdRef = useRef<string | null>(null);
  const myUserIdRef = useRef<string | null>(null);
  const listenersRef = useRef<Set<WSEventHandler>>(new Set());
  const reconnectAttemptRef = useRef(0);
  const reconnectTimerRef = useRef<number | null>(null);
  const pingTimerRef = useRef<number | null>(null);

  const pushNotification = useCallback((notif: FloatingNotification) => {
    setNotifications((prev) => [notif, ...prev.filter((n) => n.id !== notif.id)].slice(0, 5));
    triggerDesktopNotification(notif.title, notif.body);
    // Auto-dismiss info/chat toasts after 12s (keep friend requests until acted upon or dismissed)
    if (notif.kind !== 'friend_request') {
      window.setTimeout(() => {
        setNotifications((prev) => prev.filter((n) => n.id !== notif.id));
      }, 12000);
    }
  }, []);

  const dismissNotification = useCallback((id: string) => {
    setNotifications((prev) => prev.filter((n) => n.id !== id));
  }, []);

  const refreshOnlineDevices = useCallback(async () => {
    try {
      const res = await api.listOnlineDevices(clientIdRef.current || undefined);
      setOnlineDevices(res.devices || []);
    } catch {}
  }, []);

  const refreshFriends = useCallback(async () => {
    try {
      const res = await api.listFriends();
      setFriends(res.friends || []);
      setIncomingFriendRequests(res.incoming || []);
      setOutgoingFriendRequests(res.outgoing || []);
    } catch {}
  }, []);

  const send = useCallback((msg: Record<string, any>): boolean => {
    const ws = wsRef.current;
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify(msg));
      return true;
    }
    return false;
  }, []);

  const subscribe = useCallback((handler: WSEventHandler) => {
    listenersRef.current.add(handler);
    return () => {
      listenersRef.current.delete(handler);
    };
  }, []);

  useEffect(() => {
    let closedByCleanup = false;

    const connect = () => {
      if (closedByCleanup) return;
      setStatus('connecting');
      const protocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
      const wsUrl = `${protocol}//${window.location.host}/ws`;

      try {
        const ws = new WebSocket(wsUrl);
        wsRef.current = ws;

        ws.onopen = () => {
          reconnectAttemptRef.current = 0;
          setStatus('connected');
          if (pingTimerRef.current) window.clearInterval(pingTimerRef.current);
          pingTimerRef.current = window.setInterval(() => {
            if (ws.readyState === WebSocket.OPEN) {
              ws.send(JSON.stringify({ type: 'ping' }));
            }
          }, 25000);
        };

        ws.onmessage = (event) => {
          try {
            const data = JSON.parse(event.data);
            if (data.type === 'hello' && data.client_id) {
              clientIdRef.current = data.client_id;
              setClientId(data.client_id);
              if (data.user_id) {
                myUserIdRef.current = data.user_id;
                setMyUserId(data.user_id);
              }
              refreshOnlineDevices();
              refreshFriends();
            } else if (data.type === 'presence_changed') {
              refreshOnlineDevices();
              refreshFriends();
            } else if (data.type === 'chat_message' && data.message) {
              const m = data.message;
              // Don't notify for our own messages
              if (m.sender_id && m.sender_id !== myUserIdRef.current) {
                const isDirect = String(m.channel || '').startsWith('dm_');
                pushNotification({
                  id: `chat_${m.id}`,
                  kind: 'chat',
                  title: isDirect ? `${m.sender_name}` : `${m.sender_name} in #${m.channel}`,
                  body: m.text,
                  timestamp: m.created_at || Math.floor(Date.now() / 1000),
                  channel: m.channel,
                  senderId: m.sender_id,
                  senderName: m.sender_name,
                  isDirect,
                });
              }
            } else if (data.type === 'friend_request_received') {
              refreshFriends();
              pushNotification({
                id: `fr_${data.request_id}`,
                kind: 'friend_request',
                title: 'New Friend Request',
                body: `${data.from_name || 'A nearby user'} wants to connect permanently.`,
                timestamp: data.created_at || Math.floor(Date.now() / 1000),
                requestId: data.request_id,
                fromUserId: data.from_user_id,
                senderName: data.from_name,
              });
            } else if (data.type === 'friend_request_accepted') {
              refreshFriends();
              if (data.user_id !== myUserIdRef.current) {
                pushNotification({
                  id: `fra_${data.request_id}_${Date.now()}`,
                  kind: 'friend_accepted',
                  title: 'Friend Request Accepted',
                  body: `${data.display_name || 'User'} is now in your permanent Friends list.`,
                  timestamp: Math.floor(Date.now() / 1000),
                });
              }
            } else if (data.type === 'friends_updated') {
              refreshFriends();
            } else if (data.type === 'p2p_file_offer' && data.payload) {
              setIncomingP2POffer({
                transfer_id: data.transfer_id,
                from_client_id: data.from_client_id,
                from_name: data.from_name || 'Nearby Peer',
                from_device: data.from_device || 'Device',
                files: data.payload.files || [],
                total_size: data.payload.total_size || 0,
              });
              triggerDesktopNotification(
                'Incoming Direct P2P Transfer',
                `${data.from_name || 'Nearby Peer'} wants to send ${data.payload.files?.length || 1} file(s)`
              );
            } else if (data.type === 'p2p_cancel') {
              setIncomingP2POffer((curr) => (curr?.transfer_id === data.transfer_id ? null : curr));
            } else if (data.type === 'pipe_offer' && data.pipe_id) {
              setIncomingPipeOffer({
                pipe_id: data.pipe_id,
                pull_token: data.pull_token,
                from_name: data.from_name || 'Nearby User',
                filename: data.filename || 'file.bin',
                size: data.size || 0,
                mime: data.mime || 'application/octet-stream',
              });
              triggerDesktopNotification(
                'Incoming Live TCP File Stream',
                `${data.from_name || 'Nearby User'} wants to stream ${data.filename}`
              );
            } else if (data.type === 'clipboard_pushed' && data.text) {
              setIncomingClipBanner({ from: data.from || 'LAN Peer', text: data.text });
            } else if (data.type === 'clipboard_image_shared' && data.image) {
              pushNotification({
                id: `cimg_${data.image.id}`,
                kind: 'clipboard_image',
                title: `Screenshot from ${data.image.sender_name || 'LAN Peer'}`,
                body: data.image.filename,
                timestamp: data.image.created_at || Math.floor(Date.now() / 1000),
                imageUrl: data.image.url,
              });
            } else if (data.type === 'device_ring') {
              playRingChime();
              pushNotification({
                id: `ring_${Date.now()}`,
                kind: 'friend_accepted',
                title: 'Device Ping!',
                body: `${data.from_name || 'Someone'} rang this device to locate it.`,
                timestamp: Math.floor(Date.now() / 1000),
              });
            } else if (data.type === 'turbo_progress') {
              setTurboIncoming({
                transfer_id: data.transfer_id,
                filename: data.filename,
                sender_name: data.sender_name || 'LAN Device',
                percent: data.percent || 0,
                speed_bps: data.speed_bps || 0,
                done: false,
              });
            } else if (data.type === 'turbo_completed') {
              setTurboIncoming({
                transfer_id: data.transfer_id,
                filename: data.filename,
                sender_name: data.sender_name || 'LAN Device',
                percent: 100,
                speed_bps: data.avg_speed_bps || 0,
                saved_path: data.saved_path,
                done: true,
              });
              triggerDesktopNotification(
                'Turbo Drop Saved to Host Disk',
                `${data.filename} saved directly to ${data.saved_path}`
              );
            }

            listenersRef.current.forEach((fn) => {
              try {
                fn(data);
              } catch {}
            });
          } catch {}
        };

        ws.onclose = () => {
          if (pingTimerRef.current) window.clearInterval(pingTimerRef.current);
          setStatus('disconnected');
          if (!closedByCleanup) {
            const delay = Math.min(15000, 800 * Math.pow(1.6, reconnectAttemptRef.current++));
            reconnectTimerRef.current = window.setTimeout(connect, delay);
          }
        };

        ws.onerror = () => {
          ws.close();
        };
      } catch {
        setStatus('disconnected');
      }
    };

    connect();

    return () => {
      closedByCleanup = true;
      if (reconnectTimerRef.current) window.clearTimeout(reconnectTimerRef.current);
      if (pingTimerRef.current) window.clearInterval(pingTimerRef.current);
      if (wsRef.current) wsRef.current.close();
    };
  }, [refreshOnlineDevices, refreshFriends, pushNotification]);

  return (
    <WSContext.Provider
      value={{
        status,
        clientId,
        myUserId,
        onlineDevices,
        refreshOnlineDevices,
        friends,
        incomingFriendRequests,
        outgoingFriendRequests,
        refreshFriends,
        notifications,
        dismissNotification,
        send,
        subscribe,
        incomingP2POffer,
        clearIncomingP2POffer: () => setIncomingP2POffer(null),
        incomingPipeOffer,
        clearIncomingPipeOffer: () => setIncomingPipeOffer(null),
        incomingClipBanner,
        dismissClipBanner: () => setIncomingClipBanner(null),
        turboIncoming,
        dismissTurboBanner: () => setTurboIncoming(null),
      }}
    >
      {children}
    </WSContext.Provider>
  );
};

export function useWS(): WSContextValue {
  const ctx = useContext(WSContext);
  if (!ctx) {
    throw new Error('useWS must be used within a WSProvider');
  }
  return ctx;
}
