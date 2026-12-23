import React, { useState, useEffect, useRef } from 'react';
import { api, copyTextToClipboard, formatBytes } from './api';
import { AuthStatus, FloatingNotification, OnlineDevice } from './types';
import { useWS } from './ws';
import { acceptP2POffer, P2PProgress, promptSaveHandlesForOffer, supportsDiskStreaming } from './p2p';
import { Navbar } from './components/Navbar';
import { SendTerminal } from './components/SendTerminal';
import { ReceiveTerminal } from './components/ReceiveTerminal';
import { DirectSharesTerminal } from './components/DirectSharesTerminal';
import { HostedSharesTerminal } from './components/HostedSharesTerminal';
import { LiveRoomsTerminal } from './components/LiveRoomsTerminal';
import { RadarChatTerminal } from './components/RadarChatTerminal';
import { ClipboardTerminal } from './components/ClipboardTerminal';
import { MediaGalleryTerminal } from './components/MediaGalleryTerminal';
import { ToolsHubTerminal } from './components/ToolsHubTerminal';
import { AdminCockpit } from './components/AdminCockpit';
import { OneToOneChatModal } from './components/OneToOneChatModal';
import {
  Lock,
  ShieldAlert,
  Zap,
  Download,
  X,
  CheckCircle,
  Clipboard,
  MessageSquare,
  UserPlus,
  Check,
  HardDrive,
  Monitor,
  Camera,
} from 'lucide-react';

const validTabs = ['send', 'receive', 'inbox', 'shares', 'rooms', 'radar', 'clipboard', 'gallery', 'tools', 'admin'];

export const App: React.FC = () => {
  const {
    incomingP2POffer,
    clearIncomingP2POffer,
    incomingPipeOffer,
    clearIncomingPipeOffer,
    send: sendWS,
    subscribe: subscribeWS,
    incomingClipBanner,
    dismissClipBanner,
    turboIncoming,
    dismissTurboBanner,
    notifications,
    dismissNotification,
    refreshFriends,
  } = useWS();

  const [auth, setAuth] = useState<AuthStatus | null>(null);
  const [p2pTargetDevice, setP2PTargetDevice] = useState<OnlineDevice | null>(null);
  const [incomingP2PProgress, setIncomingP2PProgress] = useState<P2PProgress | null>(null);
  const p2pRecvControllerRef = useRef<{ cancel: () => void } | null>(null);

  // Global floating DM chat window (can be launched from ANY floating notification!)
  const [globalChatTarget, setGlobalChatTarget] = useState<{ id: string; name: string } | null>(null);

  // Incoming WebRTC Screen Cast viewer + Continuity Camera capture modal
  const [incomingCastFrom, setIncomingCastFrom] = useState<{ clientId: string; name: string } | null>(null);
  const castVideoRef = useRef<HTMLVideoElement | null>(null);
  const castRecvPcRef = useRef<RTCPeerConnection | null>(null);
  const [cameraReqFrom, setCameraReqFrom] = useState<{ clientId: string; name: string } | null>(null);

  useEffect(() => {
    return subscribeWS(async (msg) => {
      if (msg.type === 'cast_offer' && msg.payload) {
        setIncomingCastFrom({ clientId: msg.from_client_id, name: msg.from_name || 'LAN Peer' });
        const pc = new RTCPeerConnection({ iceServers: [] });
        castRecvPcRef.current = pc;
        pc.ontrack = (ev) => {
          if (castVideoRef.current && ev.streams[0]) {
            castVideoRef.current.srcObject = ev.streams[0];
          }
        };
        pc.onicecandidate = (ev) => {
          if (ev.candidate) {
            sendWS({ type: 'cast_ice', target_client_id: msg.from_client_id, payload: ev.candidate });
          }
        };
        await pc.setRemoteDescription(new RTCSessionDescription(msg.payload));
        const answer = await pc.createAnswer();
        await pc.setLocalDescription(answer);
        sendWS({ type: 'cast_answer', target_client_id: msg.from_client_id, payload: answer });
      } else if (msg.type === 'cast_ice' && castRecvPcRef.current && msg.payload) {
        try {
          await castRecvPcRef.current.addIceCandidate(new RTCIceCandidate(msg.payload));
        } catch {}
      } else if (msg.type === 'cast_stop') {
        castRecvPcRef.current?.close();
        castRecvPcRef.current = null;
        setIncomingCastFrom(null);
      } else if (msg.type === 'camera_request') {
        setCameraReqFrom({ clientId: msg.from_client_id, name: msg.from_name || 'Host PC' });
      }
    });
  }, [subscribeWS, sendWS]);

  const [shareRouteToken, setShareRouteToken] = useState<string | undefined>(() => {
    const parts = window.location.pathname.replace(/^\/+/, '').split('/');
    if (parts[0] === 'share' && parts[1]) return parts[1];
    return undefined;
  });

  const getInitialTab = (): string => {
    const rawPath = window.location.pathname.replace(/^\/+/, '').split('/')[0];
    if (rawPath === 'share') return 'receive';
    if (rawPath && validTabs.includes(rawPath)) return rawPath;
    const saved = localStorage.getItem('sd_active_tab');
    if (saved && validTabs.includes(saved)) return saved;
    return 'send';
  };

  const [activeTab, setActiveTabState] = useState<string>(getInitialTab);

  const setActiveTab = (tab: string) => {
    setActiveTabState(tab);
    setShareRouteToken(undefined);
    localStorage.setItem('sd_active_tab', tab);
    if (window.location.pathname !== `/${tab}`) {
      window.history.pushState({ tab }, '', `/${tab}`);
    }
  };

  useEffect(() => {
    if (window.location.pathname === '/' || window.location.pathname === '') {
      window.history.replaceState({ tab: activeTab }, '', `/${activeTab}`);
    }

    const onPopState = () => {
      const parts = window.location.pathname.replace(/^\/+/, '').split('/');
      if (parts[0] === 'share' && parts[1]) {
        setShareRouteToken(parts[1]);
        setActiveTabState('receive');
        return;
      }
      if (parts[0] && validTabs.includes(parts[0])) {
        setShareRouteToken(undefined);
        setActiveTabState(parts[0]);
        localStorage.setItem('sd_active_tab', parts[0]);
      }
    };
    window.addEventListener('popstate', onPopState);
    return () => window.removeEventListener('popstate', onPopState);
  }, [activeTab]);

  const [sidebarCollapsed, setSidebarCollapsed] = useState<boolean>(() => {
    return localStorage.getItem('sd_sidebar_collapsed') === 'true';
  });

  const [theme, setTheme] = useState<'dark' | 'light'>(() => {
    const saved = localStorage.getItem('sd_theme');
    if (saved === 'dark' || saved === 'light') return saved;
    return window.matchMedia && window.matchMedia('(prefers-color-scheme: light)').matches ? 'light' : 'dark';
  });

  const [showAuthModal, setShowAuthModal] = useState<boolean>(false);
  const [authMode, setAuthMode] = useState<'login' | 'register'>('login');
  const [authUsername, setAuthUsername] = useState('');
  const [authPassword, setAuthPassword] = useState('');
  const [authDisplayName, setAuthDisplayName] = useState('');
  const [authError, setAuthError] = useState<string | null>(null);

  useEffect(() => {
    document.documentElement.classList.toggle('dark', theme === 'dark');
    document.documentElement.setAttribute('data-theme', theme);
    localStorage.setItem('sd_theme', theme);
  }, [theme]);

  useEffect(() => {
    localStorage.setItem('sd_sidebar_collapsed', sidebarCollapsed ? 'true' : 'false');
  }, [sidebarCollapsed]);

  useEffect(() => {
    let wakeLock: any = null;
    const requestWakeLock = async () => {
      try {
        if ('wakeLock' in navigator) {
          wakeLock = await (navigator as any).wakeLock.request('screen');
        }
      } catch {}
    };
    requestWakeLock();
    return () => {
      if (wakeLock) wakeLock.release();
    };
  }, []);

  const fetchAuthStatus = async () => {
    try {
      const status = await api.getAuthStatus();
      setAuth(status);
    } catch {
      setAuth({
        configured: true,
        role: 'guest',
        is_admin: false,
        authenticated: false,
        user: { id: 'gst_offline', username: 'OfflineGuest', display_name: 'Offline Guest', role: 'guest' },
        can_setup: false,
        guest_permissions: ['send', 'receive'],
        admin_permissions: [],
      });
    }
  };

  useEffect(() => {
    fetchAuthStatus();
  }, []);

  const toggleTheme = () => setTheme((prev) => (prev === 'dark' ? 'light' : 'dark'));

  const handleLogout = async () => {
    try {
      await api.logout();
      fetchAuthStatus();
    } catch {}
  };

  const handleAuthSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setAuthError(null);
    try {
      if (authMode === 'login') {
        await api.login({ username: authUsername.trim(), password: authPassword });
      } else {
        await api.register({
          username: authUsername.trim(),
          password: authPassword,
          display_name: authDisplayName.trim() || undefined,
        });
      }
      setShowAuthModal(false);
      setAuthUsername('');
      setAuthPassword('');
      setAuthDisplayName('');
      fetchAuthStatus();
      refreshFriends();
    } catch (err: any) {
      setAuthError(err.message || 'Authentication failed');
    }
  };

  // Accept P2P Offer with Direct-to-Disk Streaming (handles 10GB-100GB+ with constant low RAM!)
  const handleAcceptP2P = async () => {
    if (!incomingP2POffer) return;
    const offer = incomingP2POffer;

    let saveHandles: Map<number, any> | undefined = undefined;
    if (supportsDiskStreaming) {
      const pick = await promptSaveHandlesForOffer(offer.files);
      if (pick.aborted) return; // user closed save dialog, keep offer open
      saveHandles = pick.handles;
    }

    clearIncomingP2POffer();
    p2pRecvControllerRef.current = acceptP2POffer({
      transferId: offer.transfer_id,
      fromClientId: offer.from_client_id,
      totalSize: offer.total_size,
      saveHandles,
      sendSignal: sendWS,
      subscribe: subscribeWS,
      onProgress: (p) => {
        setIncomingP2PProgress(p);
        if (p.state === 'completed') {
          setTimeout(() => setIncomingP2PProgress(null), 6000);
        }
      },
    });
  };

  const handleRejectP2P = () => {
    if (!incomingP2POffer) return;
    sendWS({
      type: 'p2p_file_reject',
      target_client_id: incomingP2POffer.from_client_id,
      transfer_id: incomingP2POffer.transfer_id,
      payload: { reason: 'Declined by user' },
    });
    clearIncomingP2POffer();
  };

  const handleQuickSendP2P = (device: OnlineDevice) => {
    setP2PTargetDevice(device);
    setActiveTab('send');
  };

  const handleRespondFriendToast = async (n: FloatingNotification, decision: 'accept' | 'decline') => {
    if (!n.requestId) return;
    try {
      await api.respondFriendRequest(n.requestId, decision);
      dismissNotification(n.id);
      refreshFriends();
    } catch (err: any) {
      alert(err.message || 'Could not respond to friend request');
    }
  };

  const handleReplyChatToast = (n: FloatingNotification) => {
    dismissNotification(n.id);
    if (n.isDirect && n.senderId) {
      setGlobalChatTarget({ id: n.senderId, name: n.senderName || 'LAN Peer' });
    } else {
      setActiveTab('radar');
    }
  };

  const isAdmin = Boolean(auth?.is_admin || auth?.user?.role === 'admin');

  return (
    <div className="min-h-screen bg-surface-50 dark:bg-surface-950 text-surface-900 dark:text-surface-100 flex flex-col font-sans transition-colors duration-200">
      <Navbar
        activeTab={activeTab}
        setActiveTab={setActiveTab}
        auth={auth}
        onLogout={handleLogout}
        theme={theme}
        toggleTheme={toggleTheme}
        collapsed={sidebarCollapsed}
        setCollapsed={setSidebarCollapsed}
      />

      <div className="flex-1 flex">
        <main
          className={`flex-1 transition-all duration-200 p-4 sm:p-6 lg:p-8 max-w-7xl mx-auto w-full ${
            sidebarCollapsed ? 'ml-16' : 'ml-56'
          }`}
        >
          {/* Global Incoming Clipboard Banner */}
          {incomingClipBanner && (
            <div className="mb-4 p-3 rounded-xl border border-emerald-500/30 bg-emerald-500/10 flex flex-col sm:flex-row sm:items-center justify-between gap-2 text-xs">
              <div className="flex items-center gap-2 truncate">
                <Clipboard size={15} className="text-emerald-500 shrink-0" />
                <span className="font-bold text-emerald-700 dark:text-emerald-300 shrink-0">
                  Clipboard from {incomingClipBanner.from}:
                </span>
                <span className="font-mono truncate">{incomingClipBanner.text}</span>
              </div>
              <div className="flex items-center gap-2 shrink-0">
                <button
                  onClick={() => {
                    copyTextToClipboard(incomingClipBanner.text);
                    dismissClipBanner();
                  }}
                  className="px-3 py-1 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white font-semibold"
                >
                  Copy
                </button>
                <button
                  onClick={dismissClipBanner}
                  className="px-2 py-1 rounded-lg border border-surface-300 dark:border-surface-700"
                >
                  Dismiss
                </button>
              </div>
            </div>
          )}

          {/* Global Turbo Direct-to-Host Live Progress Banner */}
          {turboIncoming && (
            <div className="mb-4 p-4 rounded-xl border border-amber-500/40 bg-amber-500/10 space-y-2 text-xs">
              <div className="flex items-center justify-between flex-wrap gap-2">
                <div className="flex items-center gap-2 font-bold text-amber-700 dark:text-amber-300">
                  {turboIncoming.done ? <CheckCircle size={16} className="text-emerald-500" /> : <Zap size={16} className="animate-pulse" />}
                  <span>
                    Turbo Host Drop from {turboIncoming.sender_name}: {turboIncoming.filename}{' '}
                    {turboIncoming.done ? '(Saved to Disk!)' : `(${turboIncoming.percent}%)`}
                  </span>
                </div>
                <div className="flex items-center gap-3 font-mono">
                  <span className="font-bold text-emerald-600 dark:text-emerald-400">
                    {formatBytes(turboIncoming.speed_bps)}/s
                  </span>
                  {turboIncoming.done && (
                    <button onClick={dismissTurboBanner} className="text-surface-500 hover:text-surface-900 dark:hover:text-surface-100">
                      Dismiss
                    </button>
                  )}
                </div>
              </div>
              <div className="w-full h-2 rounded-full bg-surface-200 dark:bg-surface-800 overflow-hidden">
                <div
                  className={`h-full transition-all duration-150 ${turboIncoming.done ? 'bg-emerald-500' : 'bg-amber-500'}`}
                  style={{ width: `${turboIncoming.percent}%` }}
                />
              </div>
              {turboIncoming.saved_path && (
                <div className="text-[11px] font-mono text-surface-600 dark:text-surface-400 truncate">
                  Saved on Host: {turboIncoming.saved_path}
                </div>
              )}
            </div>
          )}

          {/* Global Active Incoming P2P Progress Bar */}
          {incomingP2PProgress && (
            <div className="mb-4 p-4 rounded-xl border border-emerald-500/40 bg-emerald-500/10 space-y-2 text-xs">
              <div className="flex items-center justify-between flex-wrap gap-2">
                <div className="flex items-center gap-2 font-bold text-emerald-700 dark:text-emerald-300">
                  {incomingP2PProgress.state === 'completed' ? (
                    <CheckCircle size={16} />
                  ) : (
                    <Zap size={16} className="animate-pulse" />
                  )}
                  <span>
                    Direct P2P Receive: {incomingP2PProgress.currentFile}{' '}
                    {incomingP2PProgress.state === 'completed' ? '(Saved!)' : `(${incomingP2PProgress.percent}%)`}
                  </span>
                  {incomingP2PProgress.diskStreaming && (
                    <span className="px-1.5 py-0.5 rounded bg-emerald-500/20 text-[10px] font-mono inline-flex items-center gap-1">
                      <HardDrive size={10} /> Direct-to-Disk
                    </span>
                  )}
                </div>
                <div className="flex items-center gap-3 font-mono">
                  <span>{formatBytes(incomingP2PProgress.speedBps)}/s</span>
                  {incomingP2PProgress.etaSeconds > 0 && incomingP2PProgress.state === 'transferring' && (
                    <span className="text-surface-500">ETA {Math.ceil(incomingP2PProgress.etaSeconds)}s</span>
                  )}
                  {incomingP2PProgress.state !== 'completed' && (
                    <button
                      onClick={() => {
                        p2pRecvControllerRef.current?.cancel();
                        setIncomingP2PProgress(null);
                      }}
                      className="text-rose-500 hover:underline"
                    >
                      Cancel
                    </button>
                  )}
                </div>
              </div>
              <div className="w-full h-2 rounded-full bg-surface-200 dark:bg-surface-800 overflow-hidden">
                <div
                  className="h-full bg-emerald-500 transition-all duration-150"
                  style={{ width: `${incomingP2PProgress.percent}%` }}
                />
              </div>
            </div>
          )}

          {/* Unauthenticated Guest Banner */}
          {auth && !auth.authenticated && (
            <div className="mb-6 p-4 rounded-xl border border-surface-200 dark:border-surface-800 bg-white dark:bg-surface-900 flex flex-col sm:flex-row sm:items-center justify-between gap-3 text-xs">
              <div className="flex items-center gap-2">
                <span className="w-2 h-2 rounded-full bg-amber-500"></span>
                <span>
                  Connected in guest session as{' '}
                  <strong className="font-mono text-emerald-600 dark:text-emerald-400">{auth.user.username}</strong>{' '}
                  (Quota: 2 GB • Signed HttpOnly Session).
                </span>
              </div>
              <div className="flex items-center gap-2">
                <button
                  onClick={() => {
                    setAuthMode('login');
                    setShowAuthModal(true);
                  }}
                  className="px-3 py-1.5 rounded-lg border border-surface-300 dark:border-surface-700 hover:bg-surface-100 dark:hover:bg-surface-800 font-medium transition-colors"
                >
                  Sign In
                </button>
                <button
                  onClick={() => {
                    setAuthMode('register');
                    setShowAuthModal(true);
                  }}
                  className="px-3 py-1.5 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white font-medium shadow-sm transition-colors"
                >
                  Create Account
                </button>
              </div>
            </div>
          )}

          {/* Active Tab Router */}
          {activeTab === 'send' && (
            <SendTerminal
              auth={auth}
              initialP2PTarget={p2pTargetDevice}
              onClearP2PTarget={() => setP2PTargetDevice(null)}
            />
          )}
          {activeTab === 'receive' && <ReceiveTerminal initialToken={shareRouteToken} />}
          {activeTab === 'inbox' && <DirectSharesTerminal />}
          {activeTab === 'shares' && <HostedSharesTerminal auth={auth} />}
          {activeTab === 'rooms' && <LiveRoomsTerminal auth={auth} />}
          {activeTab === 'radar' && <RadarChatTerminal auth={auth} onQuickSendP2P={handleQuickSendP2P} />}
          {activeTab === 'clipboard' && <ClipboardTerminal auth={auth} />}
          {activeTab === 'gallery' && <MediaGalleryTerminal />}
          {activeTab === 'tools' && <ToolsHubTerminal auth={auth} />}
          {activeTab === 'admin' &&
            (isAdmin ? (
              <AdminCockpit />
            ) : (
              <div className="p-8 rounded-xl border border-rose-500/20 bg-rose-500/5 text-center space-y-3 max-w-md mx-auto mt-12">
                <ShieldAlert size={32} className="mx-auto text-rose-500" />
                <h2 className="font-bold text-base">Administrator Privileges Required</h2>
                <p className="text-xs text-surface-500">
                  Sign in with an administrator account to access telemetry, storage audits, and RBAC controls.
                </p>
                <button
                  onClick={() => {
                    setAuthMode('login');
                    setShowAuthModal(true);
                  }}
                  className="px-4 py-2 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white text-xs font-semibold"
                >
                  Sign In as Admin
                </button>
              </div>
            ))}
        </main>
      </div>

      {/* Floating Windows-Style Notification Stack (Chat Messages & Friend Requests) */}
      {notifications.length > 0 && (
        <div className="fixed bottom-5 right-5 z-50 w-80 sm:w-96 flex flex-col gap-2.5 pointer-events-none">
          {notifications.map((n) => (
            <div
              key={n.id}
              className="pointer-events-auto rounded-2xl border border-surface-200 dark:border-surface-700 bg-white/95 dark:bg-surface-900/95 backdrop-blur-xl shadow-2xl p-4 space-y-2.5 ring-1 ring-emerald-500/20"
            >
              <div className="flex items-start justify-between gap-2">
                <div className="flex items-center gap-2.5 min-w-0">
                  <div
                    className={`w-8 h-8 rounded-xl flex items-center justify-center shrink-0 ${
                      n.kind === 'friend_request'
                        ? 'bg-blue-500/15 text-blue-500'
                        : 'bg-emerald-500/15 text-emerald-500'
                    }`}
                  >
                    {n.kind === 'friend_request' ? (
                      <UserPlus size={16} />
                    ) : n.kind === 'friend_accepted' ? (
                      <Check size={16} />
                    ) : (
                      <MessageSquare size={16} />
                    )}
                  </div>
                  <div className="min-w-0">
                    <div className="flex items-center gap-1.5">
                      <span className="font-bold text-xs text-surface-900 dark:text-surface-100 truncate">
                        {n.title}
                      </span>
                      {n.kind === 'chat' && n.isDirect && (
                        <span className="px-1.5 py-0.5 rounded text-[9px] font-bold uppercase bg-emerald-500/15 text-emerald-600 dark:text-emerald-400">
                          DM
                        </span>
                      )}
                    </div>
                    <span className="text-[10px] font-mono text-surface-400">
                      {new Date(n.timestamp * 1000).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}
                    </span>
                  </div>
                </div>
                <button
                  onClick={() => dismissNotification(n.id)}
                  className="p-1 rounded-lg text-surface-400 hover:text-surface-900 dark:hover:text-surface-100 hover:bg-surface-100 dark:hover:bg-surface-800"
                  title="Dismiss"
                >
                  <X size={14} />
                </button>
              </div>

              <p className="text-xs text-surface-700 dark:text-surface-300 line-clamp-2 break-words pl-10">
                {n.body}
              </p>

              {n.kind === 'clipboard_image' && n.imageUrl && (
                <div className="pl-10 space-y-1.5">
                  <img src={n.imageUrl} alt={n.body} className="w-full max-h-32 object-cover rounded-lg border border-surface-200 dark:border-surface-700" />
                  <a
                    href={n.imageUrl}
                    download={n.body}
                    className="inline-flex items-center gap-1 text-[11px] text-emerald-600 dark:text-emerald-400 font-semibold hover:underline"
                  >
                    <Download size={11} /> Download Screenshot
                  </a>
                </div>
              )}

              {n.kind === 'chat' && (
                <div className="flex justify-end gap-2 pl-10">
                  <button
                    onClick={() => handleReplyChatToast(n)}
                    className="px-3 py-1 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white text-[11px] font-semibold flex items-center gap-1"
                  >
                    <MessageSquare size={11} /> {n.isDirect ? 'Open Chat & Reply' : 'View Channel'}
                  </button>
                </div>
              )}

              {n.kind === 'friend_request' && (
                <div className="flex justify-end gap-2 pl-10">
                  <button
                    onClick={() => handleRespondFriendToast(n, 'decline')}
                    className="px-3 py-1 rounded-lg border border-surface-300 dark:border-surface-700 text-[11px] font-medium hover:bg-surface-100 dark:hover:bg-surface-800"
                  >
                    Decline
                  </button>
                  <button
                    onClick={() => handleRespondFriendToast(n, 'accept')}
                    className="px-3 py-1 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white text-[11px] font-semibold flex items-center gap-1"
                  >
                    <Check size={11} /> Accept Friend
                  </button>
                </div>
              )}
            </div>
          ))}
        </div>
      )}

      {/* Global Quick-Reply Floating 1-to-1 Chat Window */}
      {globalChatTarget && (
        <OneToOneChatModal
          target={globalChatTarget}
          myId={auth?.user?.id || 'gst_local'}
          myName={auth?.user?.display_name || auth?.user?.username || 'Local Peer'}
          onClose={() => setGlobalChatTarget(null)}
        />
      )}

      {/* Incoming Live WebRTC Screen Cast Viewer Modal */}
      {incomingCastFrom && (
        <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/80 backdrop-blur-sm">
          <div className="bg-surface-900 border border-blue-500/40 rounded-2xl max-w-4xl w-full overflow-hidden shadow-2xl">
            <div className="p-3 border-b border-surface-800 flex items-center justify-between text-xs text-white">
              <span className="font-bold flex items-center gap-2">
                <Monitor size={15} className="text-blue-400" />
                Live Screen Cast from {incomingCastFrom.name}
              </span>
              <button
                onClick={() => {
                  castRecvPcRef.current?.close();
                  castRecvPcRef.current = null;
                  setIncomingCastFrom(null);
                }}
                className="p-1 text-surface-400 hover:text-white"
              >
                <X size={18} />
              </button>
            </div>
            <video ref={castVideoRef} autoPlay playsInline muted className="w-full max-h-[75vh] bg-black" />
          </div>
        </div>
      )}

      {/* Continuity Camera Request Modal (Works on iOS & Android over HTTP or HTTPS!) */}
      {cameraReqFrom && (
        <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/70 backdrop-blur-sm">
          <div className="bg-white dark:bg-surface-900 border border-emerald-500/40 rounded-2xl p-6 max-w-sm w-full space-y-4 shadow-2xl text-center">
            <Camera size={32} className="mx-auto text-emerald-500" />
            <h3 className="font-bold text-base">Continuity Camera Request</h3>
            <p className="text-xs text-surface-500">
              <strong>{cameraReqFrom.name}</strong> requested a quick photo from your camera.
            </p>
            <div className="flex gap-2">
              <button
                onClick={() => setCameraReqFrom(null)}
                className="flex-1 py-2 rounded-lg border border-surface-300 dark:border-surface-700 text-xs font-medium"
              >
                Cancel
              </button>
              <label className="flex-1 py-2 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white text-xs font-semibold cursor-pointer">
                Open Camera
                <input
                  type="file"
                  accept="image/*"
                  capture="environment"
                  className="hidden"
                  onChange={(e) => {
                    const f = e.target.files?.[0];
                    if (!f) return;
                    const reader = new FileReader();
                    reader.onload = () => {
                      sendWS({
                        type: 'camera_photo',
                        target_client_id: cameraReqFrom.clientId,
                        payload: { dataUrl: String(reader.result || '') },
                      });
                      setCameraReqFrom(null);
                    };
                    reader.readAsDataURL(f);
                  }}
                />
              </label>
            </div>
          </div>
        </div>
      )}

      {/* Global Incoming Live Zero-Disk TCP Pipe Offer Modal (Works on ALL Browsers / 10GB+!) */}
      {incomingPipeOffer && (
        <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/60 backdrop-blur-sm">
          <div className="bg-white dark:bg-surface-900 border border-amber-500/40 rounded-2xl p-6 max-w-md w-full space-y-4 shadow-2xl">
            <div className="flex items-start justify-between">
              <div className="flex items-center gap-3">
                <div className="w-10 h-10 rounded-xl bg-amber-500/15 text-amber-500 flex items-center justify-center">
                  <Zap size={20} />
                </div>
                <div>
                  <h3 className="font-bold text-base">Live Kernel-TCP File Stream</h3>
                  <p className="text-xs text-surface-500">
                    <strong>{incomingPipeOffer.from_name}</strong> wants to stream directly to your Downloads
                  </p>
                </div>
              </div>
              <button
                onClick={() => {
                  api.pipeReject(incomingPipeOffer.pipe_id).catch(() => {});
                  clearIncomingPipeOffer();
                }}
                className="text-surface-400 hover:text-surface-900 dark:hover:text-surface-100"
              >
                <X size={18} />
              </button>
            </div>

            <div className="p-3 rounded-xl bg-surface-50 dark:bg-surface-950 border border-surface-200 dark:border-surface-800 flex items-center justify-between gap-2 text-xs font-mono">
              <span className="truncate font-bold">{incomingPipeOffer.filename}</span>
              <span className="text-emerald-600 dark:text-emerald-400 shrink-0 font-bold">
                {formatBytes(incomingPipeOffer.size)}
              </span>
            </div>

            <p className="text-[11px] text-surface-500">
              Streams via native browser download manager (0 server disk, 0 browser RAM, full TCP speed on Firefox, Chrome, Safari, Android &amp; iOS).
            </p>

            <div className="flex gap-2">
              <button
                onClick={() => {
                  api.pipeReject(incomingPipeOffer.pipe_id).catch(() => {});
                  clearIncomingPipeOffer();
                }}
                className="flex-1 py-2 rounded-lg border border-surface-300 dark:border-surface-700 text-xs font-medium hover:bg-surface-100 dark:hover:bg-surface-800"
              >
                Decline
              </button>
              <a
                href={`/api/pipe/${incomingPipeOffer.pipe_id}/pull?token=${encodeURIComponent(incomingPipeOffer.pull_token)}`}
                onClick={() => setTimeout(() => clearIncomingPipeOffer(), 250)}
                className="flex-1 py-2 rounded-lg bg-amber-600 hover:bg-amber-700 text-white font-semibold text-xs flex items-center justify-center gap-1.5"
              >
                <Download size={14} /> Accept &amp; Save Direct
              </a>
            </div>
          </div>
        </div>
      )}

      {/* Global Incoming Direct P2P Transfer Offer Modal */}
      {incomingP2POffer && (
        <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/60 backdrop-blur-sm">
          <div className="bg-white dark:bg-surface-900 border border-emerald-500/40 rounded-2xl p-6 max-w-md w-full space-y-4 shadow-2xl">
            <div className="flex items-start justify-between">
              <div className="flex items-center gap-3">
                <div className="w-10 h-10 rounded-xl bg-emerald-500/15 text-emerald-500 flex items-center justify-center">
                  <Zap size={20} />
                </div>
                <div>
                  <h3 className="font-bold text-base">Direct LAN P2P Drop</h3>
                  <p className="text-xs text-surface-500">
                    <strong>{incomingP2POffer.from_name}</strong> ({incomingP2POffer.from_device}) wants to stream directly to you
                  </p>
                </div>
              </div>
              <button onClick={handleRejectP2P} className="text-surface-400 hover:text-surface-900 dark:hover:text-surface-100">
                <X size={18} />
              </button>
            </div>

            <div className="p-3 rounded-xl bg-surface-50 dark:bg-surface-950 border border-surface-200 dark:border-surface-800 space-y-1 max-h-36 overflow-y-auto text-xs font-mono">
              {incomingP2POffer.files.map((f, i) => (
                <div key={i} className="flex justify-between gap-2">
                  <span className="truncate">{f.name}</span>
                  <span className="text-surface-500 shrink-0">{formatBytes(f.size)}</span>
                </div>
              ))}
              <div className="pt-1.5 mt-1.5 border-t border-surface-200 dark:border-surface-800 flex justify-between font-bold">
                <span>Total ({incomingP2POffer.files.length} files)</span>
                <span className="text-emerald-600 dark:text-emerald-400">{formatBytes(incomingP2POffer.total_size)}</span>
              </div>
            </div>

            <p className="text-[11px] text-surface-500">
              {supportsDiskStreaming
                ? 'Direct-to-Disk Streaming enabled — handles 10GB+ files at full LAN speed with constant low RAM & zero server storage.'
                : 'Transfers directly peer-to-peer over WebRTC DataChannel (DTLS encrypted, zero server storage).'}
            </p>

            <div className="flex gap-2">
              <button
                onClick={handleRejectP2P}
                className="flex-1 py-2 rounded-lg border border-surface-300 dark:border-surface-700 text-xs font-medium hover:bg-surface-100 dark:hover:bg-surface-800"
              >
                Decline
              </button>
              <button
                onClick={handleAcceptP2P}
                className="flex-1 py-2 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white font-semibold text-xs flex items-center justify-center gap-1.5"
              >
                <Download size={14} /> {supportsDiskStreaming ? 'Save Direct to Disk' : 'Accept Direct Stream'}
              </button>
            </div>
          </div>
        </div>
      )}

      {/* Auth Modal (Login / Register) */}
      {showAuthModal && (
        <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/60 backdrop-blur-sm">
          <form
            onSubmit={handleAuthSubmit}
            className="bg-white dark:bg-surface-900 border border-surface-200 dark:border-surface-800 rounded-2xl p-6 max-w-sm w-full space-y-4 shadow-2xl relative"
          >
            <div className="flex items-center justify-between">
              <h3 className="font-bold text-base flex items-center gap-2">
                <Lock size={16} className="text-emerald-500" />
                {authMode === 'login' ? 'Sign In to SecureDrop' : 'Create Member Account'}
              </h3>
              <button
                type="button"
                onClick={() => setShowAuthModal(false)}
                className="text-surface-400 hover:text-surface-900 dark:hover:text-surface-100"
              >
                ✕
              </button>
            </div>

            {authError && (
              <div className="p-2.5 rounded-lg bg-rose-500/10 border border-rose-500/20 text-rose-600 dark:text-rose-400 text-xs">
                {authError}
              </div>
            )}

            <div>
              <label className="block text-xs font-medium text-surface-600 dark:text-surface-400 mb-1">Username</label>
              <input
                type="text"
                required
                value={authUsername}
                onChange={(e) => setAuthUsername(e.target.value)}
                className="w-full px-3 py-1.5 text-xs rounded-lg border border-surface-300 dark:border-surface-700 bg-surface-50 dark:bg-surface-950 focus:outline-none focus:border-emerald-500"
              />
            </div>

            {authMode === 'register' && (
              <div>
                <label className="block text-xs font-medium text-surface-600 dark:text-surface-400 mb-1">
                  Display Name (Optional)
                </label>
                <input
                  type="text"
                  value={authDisplayName}
                  onChange={(e) => setAuthDisplayName(e.target.value)}
                  className="w-full px-3 py-1.5 text-xs rounded-lg border border-surface-300 dark:border-surface-700 bg-surface-50 dark:bg-surface-950 focus:outline-none focus:border-emerald-500"
                />
              </div>
            )}

            <div>
              <label className="block text-xs font-medium text-surface-600 dark:text-surface-400 mb-1">Password</label>
              <input
                type="password"
                required
                value={authPassword}
                onChange={(e) => setAuthPassword(e.target.value)}
                className="w-full px-3 py-1.5 text-xs rounded-lg border border-surface-300 dark:border-surface-700 bg-surface-50 dark:bg-surface-950 focus:outline-none focus:border-emerald-500"
              />
            </div>

            <button
              type="submit"
              className="w-full py-2 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white font-semibold text-xs shadow-sm transition-colors"
            >
              {authMode === 'login' ? 'Authenticate' : 'Register Account'}
            </button>

            <div className="text-center pt-1 text-xs text-surface-500">
              {authMode === 'login' ? (
                <span>
                  Need an account?{' '}
                  <button
                    type="button"
                    onClick={() => {
                      setAuthMode('register');
                      setAuthError(null);
                    }}
                    className="text-emerald-600 dark:text-emerald-400 font-semibold hover:underline"
                  >
                    Register
                  </button>
                </span>
              ) : (
                <span>
                  Already registered?{' '}
                  <button
                    type="button"
                    onClick={() => {
                      setAuthMode('login');
                      setAuthError(null);
                    }}
                    className="text-emerald-600 dark:text-emerald-400 font-semibold hover:underline"
                  >
                    Sign In
                  </button>
                </span>
              )}
            </div>
          </form>
        </div>
      )}
    </div>
  );
};
