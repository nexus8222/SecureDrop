import React, { useState, useEffect, useRef, useCallback } from 'react';
import {
  Radio,
  Send,
  MessageSquare,
  ShieldCheck,
  Clipboard,
  Key,
  RefreshCw,
  Radar,
  Zap,
  Laptop,
  Smartphone,
  ExternalLink,
  Network,
  UserPlus,
  UserCheck,
  UserMinus,
  Users,
  Check,
  X,
  Clock,
  Bell,
} from 'lucide-react';
import { api } from '../api';
import { PeerDevice, ChatMessage, AuthStatus, OnlineDevice, DiscoveryInterface, FriendContact } from '../types';
import { useWS } from '../ws';
import { OneToOneChatModal } from './OneToOneChatModal';

interface RadarChatProps {
  auth: AuthStatus | null;
  onQuickSendP2P?: (device: OnlineDevice) => void;
}

export const RadarChatTerminal: React.FC<RadarChatProps> = ({ auth, onQuickSendP2P }) => {
  const {
    onlineDevices,
    refreshOnlineDevices,
    friends,
    incomingFriendRequests,
    outgoingFriendRequests,
    refreshFriends,
    subscribe,
  } = useWS();
  const nearbyDevices = onlineDevices.filter((d) => !d.is_self);

  const [peers, setPeers] = useState<PeerDevice[]>([]);
  const [interfaces, setInterfaces] = useState<DiscoveryInterface[]>([]);
  const [loading, setLoading] = useState(true);
  const [probing, setProbing] = useState(false);
  const [scanning, setScanning] = useState(false);
  const [scanSummary, setScanSummary] = useState<string | null>(null);
  const [desktopNotifPerm, setDesktopNotifPerm] = useState<string>(() =>
    typeof window !== 'undefined' && 'Notification' in window ? Notification.permission : 'unsupported'
  );

  // Add Friend by Username input
  const [addFriendInput, setAddFriendInput] = useState('');
  const [friendStatusMsg, setFriendStatusMsg] = useState<string | null>(null);

  // Clipboard Push State
  const [pushTarget, setPushTarget] = useState<{ name: string; deviceId?: string; username?: string } | null>(null);
  const [pushText, setPushText] = useState('');

  // SAS Pairing Handshake State
  const [pairingDevice, setPairingDevice] = useState<PeerDevice | null>(null);
  const [pairingPin, setPairingPin] = useState<string | null>(null);
  const [pairingRequestId, setPairingRequestId] = useState<string | null>(null);
  const [verifyPinInput, setVerifyPinInput] = useState('');

  // Ephemeral Chat State
  const [chatChannel, setChatChannel] = useState('general');
  const [messages, setMessages] = useState<ChatMessage[]>([]);
  const [chatInput, setChatInput] = useState('');
  const [directChatTarget, setDirectChatTarget] = useState<{ id: string; name: string; username?: string } | null>(null);
  const chatEndRef = useRef<HTMLDivElement | null>(null);

  const friendIds = new Set(friends.map((f) => f.user_id));
  const outgoingIds = new Set(outgoingFriendRequests.map((f) => f.user_id));
  const incomingByUserId = new Map(incomingFriendRequests.map((f) => [f.user_id, f]));

  const fetchPeers = useCallback(async () => {
    setLoading(true);
    try {
      const res = await api.listPeers();
      setPeers(res.peers || []);
    } catch {
      // ignore
    } finally {
      setLoading(false);
    }
  }, []);

  const fetchChat = useCallback(async (channel: string) => {
    try {
      const res = await api.getChat(channel);
      setMessages(res.messages || []);
    } catch {}
  }, []);

  useEffect(() => {
    fetchPeers();
    refreshOnlineDevices();
    refreshFriends();
    api.getDiscoveryInterfaces().then((res) => setInterfaces(res.interfaces || [])).catch(() => {});
  }, [fetchPeers, refreshOnlineDevices, refreshFriends]);

  useEffect(() => {
    fetchChat(chatChannel);
  }, [chatChannel, fetchChat]);

  useEffect(() => {
    return subscribe((data) => {
      if (data.type === 'peer_seen') {
        fetchPeers();
      } else if (data.type === 'chat_message' && data.message?.channel === chatChannel) {
        setMessages((prev) => {
          if (prev.some((m) => m.id === data.message.id)) return prev;
          return [...prev, data.message];
        });
      }
    });
  }, [subscribe, chatChannel, fetchPeers]);

  useEffect(() => {
    chatEndRef.current?.scrollIntoView({ behavior: 'smooth' });
  }, [messages]);

  const handleEnableDesktopNotifs = async () => {
    if (typeof window === 'undefined' || !('Notification' in window)) return;
    const perm = await Notification.requestPermission();
    setDesktopNotifPerm(perm);
  };

  const handleProbe = async () => {
    setProbing(true);
    try {
      await api.probePeers();
      refreshOnlineDevices();
      refreshFriends();
      setTimeout(fetchPeers, 900);
    } catch {} finally {
      setProbing(false);
    }
  };

  const handleDeepSubnetScan = async () => {
    setScanning(true);
    setScanSummary('Sweeping local /24 subnet for SecureDrop nodes...');
    try {
      const res = await api.scanSubnet();
      if (res.status === 'cooldown') {
        setScanSummary('Scan recently completed — wait a few seconds before rescanning.');
      } else {
        setScanSummary(`Scanned ${res.scanned_hosts} LAN hosts • Discovered ${res.discovered} node(s).`);
      }
      await fetchPeers();
    } catch (err: any) {
      setScanSummary(`Subnet scan failed: ${err.message}`);
    } finally {
      setScanning(false);
    }
  };

  const handleSendFriendRequest = async (opts: { userId?: string; username?: string; displayName?: string }) => {
    setFriendStatusMsg(null);
    try {
      const res = await api.sendFriendRequest({
        target_user_id: opts.userId,
        target_username: opts.username,
        target_display_name: opts.displayName,
      });
      setFriendStatusMsg(res.message || (res.status === 'accepted' ? 'Added to Friends!' : 'Friend request sent!'));
      setAddFriendInput('');
      refreshFriends();
      setTimeout(() => setFriendStatusMsg(null), 4000);
    } catch (err: any) {
      setFriendStatusMsg(err.message || 'Could not send friend request');
    }
  };

  const handleRespondFriend = async (requestId: string, decision: 'accept' | 'decline') => {
    try {
      await api.respondFriendRequest(requestId, decision);
      refreshFriends();
    } catch (err: any) {
      alert(err.message || 'Action failed');
    }
  };

  const handleRemoveFriend = async (friend: FriendContact) => {
    if (!confirm(`Remove ${friend.display_name} from your permanent Friends list?`)) return;
    try {
      await api.removeFriend(friend.user_id);
      refreshFriends();
    } catch (err: any) {
      alert(err.message || 'Could not remove friend');
    }
  };

  const handlePushClipboard = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!pushTarget || !pushText.trim()) return;
    try {
      await api.pushClipboard(pushText.trim(), pushTarget.deviceId, pushTarget.username);
      setPushTarget(null);
      setPushText('');
    } catch (err: any) {
      alert(`Clipboard push failed: ${err.message}`);
    }
  };

  const handleStartPairing = async (target: PeerDevice) => {
    setPairingDevice(target);
    try {
      const res = await api.pairRequest(target.device_id);
      setPairingRequestId(res.request_id);
      setPairingPin(res.pin);
    } catch (err: any) {
      alert(`Pairing request failed: ${err.message}`);
    }
  };

  const handleVerifyPairing = async () => {
    if (!pairingRequestId || !verifyPinInput.trim()) return;
    try {
      await api.pairVerify(pairingRequestId, verifyPinInput.trim());
      setPairingDevice(null);
      setPairingPin(null);
      setPairingRequestId(null);
      setVerifyPinInput('');
      fetchPeers();
    } catch (err: any) {
      alert(`Verification failed: ${err.message}`);
    }
  };

  const handleSendChatMessage = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!chatInput.trim()) return;
    const txt = chatInput.trim();
    setChatInput('');
    const sender = auth?.user?.display_name || auth?.user?.username || 'LAN Peer';
    try {
      await api.sendChat(chatChannel, txt, sender);
    } catch {}
  };

  const physicalIfaces = interfaces.filter((i) => !i.is_virtual);

  return (
    <div className="grid grid-cols-1 lg:grid-cols-3 gap-6">
      {/* Left 2 Cols: Friends + Nearby Active Devices + Host Nodes */}
      <div className="lg:col-span-2 space-y-5">
        <div className="p-6 rounded-xl border border-surface-200 dark:border-surface-800 bg-white dark:bg-surface-900 space-y-5">
          {/* Header */}
          <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3">
            <div>
              <h2 className="font-bold text-lg flex items-center gap-2">
                <Radio size={18} className="text-emerald-500 animate-pulse" />
                Nearby Radar &amp; Contacts
              </h2>
              <p className="text-xs text-surface-500">
                Live Mesh Presence + Permanent Friends + UDP Multicast + mDNS + Active Subnet Scan.
              </p>
            </div>

            <div className="flex flex-wrap items-center gap-2">
              {desktopNotifPerm === 'default' && (
                <button
                  onClick={handleEnableDesktopNotifs}
                  className="flex items-center gap-1.5 px-3 py-1.5 rounded-lg border border-blue-500/30 bg-blue-500/10 text-blue-600 dark:text-blue-400 text-xs font-medium hover:bg-blue-500/20"
                  title="Enable Windows/macOS/Android desktop pop-up notifications when tab is minimized"
                >
                  <Bell size={13} /> Enable OS Alerts
                </button>
              )}

              <button
                onClick={handleProbe}
                disabled={probing}
                className="flex items-center gap-1.5 px-3 py-1.5 rounded-lg border border-surface-300 dark:border-surface-700 text-xs font-medium hover:bg-surface-100 dark:hover:bg-surface-800 transition-colors"
              >
                <RefreshCw size={13} className={probing ? 'animate-spin' : ''} /> Quick Probe
              </button>

              <button
                onClick={handleDeepSubnetScan}
                disabled={scanning}
                className="flex items-center gap-1.5 px-3 py-1.5 rounded-lg bg-emerald-600 hover:bg-emerald-700 disabled:opacity-50 text-white text-xs font-semibold shadow-sm transition-colors"
              >
                <Radar size={13} className={scanning ? 'animate-spin' : ''} />
                {scanning ? 'Scanning...' : 'Deep LAN Scan'}
              </button>
            </div>
          </div>

          {/* Active Network Interfaces Strip */}
          {physicalIfaces.length > 0 && (
            <div className="flex flex-wrap items-center gap-2 p-2.5 rounded-lg bg-surface-50 dark:bg-surface-950 border border-surface-200 dark:border-surface-800 text-[11px] font-mono">
              <span className="flex items-center gap-1 text-surface-500 font-semibold">
                <Network size={12} className="text-emerald-500" /> Active LAN:
              </span>
              {physicalIfaces.map((ifc) => (
                <span
                  key={ifc.ip}
                  className="px-2 py-0.5 rounded bg-white dark:bg-surface-900 border border-surface-200 dark:border-surface-800 text-surface-700 dark:text-surface-300"
                >
                  {ifc.name}: {ifc.ip}/{ifc.prefixlen}
                </span>
              ))}
              {scanSummary && <span className="ml-auto text-emerald-600 dark:text-emerald-400">{scanSummary}</span>}
            </div>
          )}

          {/* SECTION 1: Permanent Friends & Incoming Friend Requests */}
          <div className="space-y-3">
            <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-2">
              <h3 className="text-xs font-bold uppercase tracking-wider text-surface-500 flex items-center gap-2">
                <Users size={13} className="text-blue-500" />
                Saved Friends &amp; Contacts ({friends.length})
              </h3>

              {/* Add friend directly by username */}
              <form
                onSubmit={(e) => {
                  e.preventDefault();
                  if (addFriendInput.trim()) {
                    handleSendFriendRequest({ username: addFriendInput.trim() });
                  }
                }}
                className="flex items-center gap-1.5"
              >
                <input
                  type="text"
                  placeholder="Add by username..."
                  value={addFriendInput}
                  onChange={(e) => setAddFriendInput(e.target.value)}
                  className="px-2.5 py-1 text-xs rounded-lg border border-surface-300 dark:border-surface-700 bg-surface-50 dark:bg-surface-950 font-mono w-40 focus:outline-none focus:border-emerald-500"
                />
                <button
                  type="submit"
                  disabled={!addFriendInput.trim()}
                  className="px-2.5 py-1 rounded-lg bg-blue-600 hover:bg-blue-700 disabled:opacity-40 text-white text-xs font-semibold flex items-center gap-1"
                >
                  <UserPlus size={12} /> Add
                </button>
              </form>
            </div>

            {friendStatusMsg && (
              <div className="px-3 py-1.5 rounded-lg bg-blue-500/10 border border-blue-500/20 text-blue-600 dark:text-blue-400 text-xs font-medium">
                {friendStatusMsg}
              </div>
            )}

            {/* Incoming Pending Friend Requests */}
            {incomingFriendRequests.length > 0 && (
              <div className="p-3 rounded-xl border border-blue-500/30 bg-blue-500/10 space-y-2">
                <div className="text-xs font-bold text-blue-700 dark:text-blue-300 flex items-center gap-1.5">
                  <UserPlus size={13} /> Pending Friend Requests ({incomingFriendRequests.length})
                </div>
                <div className="space-y-2">
                  {incomingFriendRequests.map((req) => (
                    <div
                      key={req.id}
                      className="p-2.5 rounded-lg bg-white dark:bg-surface-900 border border-surface-200 dark:border-surface-800 flex items-center justify-between gap-2 text-xs"
                    >
                      <div className="min-w-0">
                        <span className="font-bold">{req.display_name}</span>{' '}
                        <span className="font-mono text-surface-400 text-[11px]">@{req.username}</span>
                      </div>
                      <div className="flex items-center gap-1.5 shrink-0">
                        <button
                          onClick={() => handleRespondFriend(req.id, 'accept')}
                          className="px-2.5 py-1 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white font-semibold flex items-center gap-1"
                        >
                          <Check size={12} /> Accept
                        </button>
                        <button
                          onClick={() => handleRespondFriend(req.id, 'decline')}
                          className="px-2 py-1 rounded-lg border border-surface-300 dark:border-surface-700 hover:bg-surface-100 dark:hover:bg-surface-800 flex items-center gap-1"
                        >
                          <X size={12} />
                        </button>
                      </div>
                    </div>
                  ))}
                </div>
              </div>
            )}

            {/* Accepted Permanent Friends Grid */}
            {friends.length > 0 ? (
              <div className="grid grid-cols-1 md:grid-cols-2 gap-3">
                {friends.map((fr) => (
                  <div
                    key={fr.user_id}
                    className={`p-4 rounded-xl border space-y-3 ${
                      fr.online
                        ? 'border-blue-500/30 bg-blue-500/5 dark:bg-blue-950/15'
                        : 'border-surface-200 dark:border-surface-800 bg-surface-50 dark:bg-surface-950'
                    }`}
                  >
                    <div className="flex items-start justify-between gap-2">
                      <div className="flex items-center gap-2.5 min-w-0">
                        <span
                          className={`w-2.5 h-2.5 rounded-full shrink-0 ${
                            fr.online ? 'bg-emerald-500 animate-pulse' : 'bg-surface-400'
                          }`}
                        />
                        <div className="min-w-0">
                          <div className="font-bold text-sm truncate">{fr.display_name}</div>
                          <div className="text-[11px] font-mono text-surface-500 truncate">
                            @{fr.username} {fr.online && fr.device_type ? `• ${fr.device_type}` : '• Offline'}
                          </div>
                        </div>
                      </div>
                      <button
                        onClick={() => handleRemoveFriend(fr)}
                        className="p-1 rounded text-surface-400 hover:text-rose-500"
                        title="Remove friend"
                      >
                        <UserMinus size={13} />
                      </button>
                    </div>

                    <div className="flex flex-wrap gap-2 pt-2 border-t border-surface-200 dark:border-surface-800/60">
                      {fr.online && fr.client_id && onQuickSendP2P && (
                        <button
                          onClick={() =>
                            onQuickSendP2P({
                              client_id: fr.client_id!,
                              user_id: fr.user_id,
                              username: fr.username,
                              display_name: fr.display_name,
                              role: fr.role,
                              device_type: fr.device_type || 'Device',
                              browser: fr.browser || 'Browser',
                              ip: 'LAN',
                              connected_at: fr.updated_at,
                              is_self: false,
                            })
                          }
                          className="flex-1 py-1.5 px-2.5 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white text-xs font-semibold flex items-center justify-center gap-1"
                        >
                          <Zap size={12} /> Send P2P
                        </button>
                      )}
                      <button
                        onClick={() => setDirectChatTarget({ id: fr.user_id, name: fr.display_name, username: fr.username })}
                        className="flex-1 py-1.5 px-2.5 rounded-lg border border-surface-300 dark:border-surface-700 hover:bg-surface-100 dark:hover:bg-surface-800 text-xs font-medium flex items-center justify-center gap-1"
                      >
                        <MessageSquare size={12} /> Chat
                      </button>
                      {fr.role !== 'guest' && (
                        <button
                          onClick={() => setPushTarget({ name: fr.display_name, username: fr.username })}
                          className="py-1.5 px-2.5 rounded-lg border border-surface-300 dark:border-surface-700 hover:bg-surface-100 dark:hover:bg-surface-800 text-xs"
                          title="Push Clipboard"
                        >
                          <Clipboard size={12} />
                        </button>
                      )}
                    </div>
                  </div>
                ))}
              </div>
            ) : (
              <div className="p-4 rounded-xl border border-dashed border-surface-200 dark:border-surface-800 text-center text-xs text-surface-500">
                No saved friends yet. Click <strong>+ Add Friend</strong> on any nearby device below or add by username to keep them permanently on your quick-share list!
              </div>
            )}
          </div>

          {/* SECTION 2: Live Nearby Active Devices Using App */}
          <div className="space-y-3 pt-3 border-t border-surface-200 dark:border-surface-800">
            <div className="flex items-center justify-between">
              <h3 className="text-xs font-bold uppercase tracking-wider text-surface-500 flex items-center gap-2">
                <span className="w-2 h-2 rounded-full bg-emerald-500 animate-pulse" />
                Active Nearby Devices ({nearbyDevices.length})
              </h3>
              <span className="text-[11px] font-mono text-surface-400">10GB+ Direct-to-Disk P2P Ready</span>
            </div>

            {nearbyDevices.length === 0 ? (
              <div className="p-5 border border-dashed border-surface-200 dark:border-surface-800 rounded-xl text-center text-xs text-surface-500">
                Open this portal on a phone, tablet, or teammate&apos;s laptop on the same LAN — it appears here immediately for 1-click P2P streaming, Friend Requests, and floating DM chat.
              </div>
            ) : (
              <div className="grid grid-cols-1 md:grid-cols-2 gap-3">
                {nearbyDevices.map((dev) => {
                  const isMobile = dev.device_type === 'iOS' || dev.device_type === 'Android';
                  const isFriend = friendIds.has(dev.user_id);
                  const isPendingOut = outgoingIds.has(dev.user_id);
                  const incomingReq = incomingByUserId.get(dev.user_id);

                  return (
                    <div
                      key={dev.client_id}
                      className="p-4 rounded-xl border border-emerald-500/25 bg-emerald-500/5 dark:bg-emerald-950/15 space-y-3"
                    >
                      <div className="flex items-start justify-between gap-2">
                        <div className="flex items-center gap-2.5 min-w-0">
                          <div className="w-9 h-9 rounded-lg bg-emerald-500/15 text-emerald-600 dark:text-emerald-400 flex items-center justify-center shrink-0">
                            {isMobile ? <Smartphone size={18} /> : <Laptop size={18} />}
                          </div>
                          <div className="min-w-0">
                            <div className="font-bold text-sm truncate">{dev.display_name}</div>
                            <div className="text-[11px] font-mono text-surface-500">
                              {dev.device_type} • {dev.browser} • {dev.ip}
                            </div>
                          </div>
                        </div>

                        {isFriend ? (
                          <span className="inline-flex items-center gap-1 px-2 py-0.5 rounded text-[10px] font-bold bg-blue-500/15 text-blue-600 dark:text-blue-400 shrink-0">
                            <UserCheck size={10} /> Friend
                          </span>
                        ) : incomingReq ? (
                          <button
                            onClick={() => handleRespondFriend(incomingReq.id, 'accept')}
                            className="inline-flex items-center gap-1 px-2 py-0.5 rounded text-[10px] font-bold bg-blue-600 text-white hover:bg-blue-700 shrink-0"
                          >
                            <Check size={10} /> Accept
                          </button>
                        ) : isPendingOut ? (
                          <span className="inline-flex items-center gap-1 px-2 py-0.5 rounded text-[10px] font-bold bg-amber-500/15 text-amber-600 dark:text-amber-400 shrink-0">
                            <Clock size={10} /> Pending
                          </span>
                        ) : (
                          <button
                            onClick={() =>
                              handleSendFriendRequest({
                                userId: dev.user_id,
                                displayName: dev.display_name,
                              })
                            }
                            className="inline-flex items-center gap-1 px-2 py-0.5 rounded text-[10px] font-bold border border-blue-500/30 bg-blue-500/10 text-blue-600 dark:text-blue-400 hover:bg-blue-500/20 shrink-0"
                            title="Send permanent friend request"
                          >
                            <UserPlus size={10} /> Add Friend
                          </button>
                        )}
                      </div>

                      <div className="flex flex-wrap gap-2 pt-2 border-t border-emerald-500/15">
                        {onQuickSendP2P && (
                          <button
                            onClick={() => onQuickSendP2P(dev)}
                            className="flex-1 py-1.5 px-2.5 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white text-xs font-semibold flex items-center justify-center gap-1"
                          >
                            <Zap size={12} /> Send P2P
                          </button>
                        )}
                        <button
                          onClick={() => setDirectChatTarget({ id: dev.user_id, name: dev.display_name, username: dev.username })}
                          className="flex-1 py-1.5 px-2.5 rounded-lg border border-surface-300 dark:border-surface-700 hover:bg-surface-100 dark:hover:bg-surface-800 text-xs font-medium flex items-center justify-center gap-1"
                        >
                          <MessageSquare size={12} /> Chat
                        </button>
                        <button
                          onClick={() =>
                            setPushTarget({
                              name: dev.display_name,
                              username: dev.role !== 'guest' ? dev.username : undefined,
                            })
                          }
                          className="py-1.5 px-2.5 rounded-lg border border-surface-300 dark:border-surface-700 hover:bg-surface-100 dark:hover:bg-surface-800 text-xs font-medium flex items-center justify-center gap-1"
                          title="Push Clipboard"
                        >
                          <Clipboard size={12} />
                        </button>
                      </div>
                    </div>
                  );
                })}
              </div>
            )}
          </div>

          {/* SECTION 3: Discovered SecureDrop Server Nodes on Network */}
          <div className="space-y-3 pt-3 border-t border-surface-200 dark:border-surface-800">
            <div className="flex items-center justify-between">
              <h3 className="text-xs font-bold uppercase tracking-wider text-surface-500">
                Discovered SecureDrop Host Nodes ({peers.length})
              </h3>
              <span className="text-[11px] font-mono text-surface-400">239.255.45.67:45678 • mDNS 5353</span>
            </div>

            {loading ? (
              <div className="py-6 text-center text-xs text-surface-500 font-mono">Listening for host beacons...</div>
            ) : peers.length === 0 ? (
              <div className="py-6 border border-dashed border-surface-200 dark:border-surface-800 rounded-xl text-center space-y-1">
                <p className="text-xs font-semibold">No Other SecureDrop Server Nodes Detected</p>
                <p className="text-[11px] text-surface-500">
                  Run SecureDrop on another computer on this LAN, or click <strong>Deep LAN Scan</strong>.
                </p>
              </div>
            ) : (
              <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
                {peers.map((peer) => (
                  <div
                    key={peer.device_id}
                    className="p-4 rounded-xl border border-surface-200 dark:border-surface-800 bg-surface-50 dark:bg-surface-950 space-y-3"
                  >
                    <div className="flex items-start justify-between gap-2">
                      <div className="min-w-0">
                        <h4 className="font-bold text-sm truncate">{peer.name}</h4>
                        <span className="text-[10px] text-surface-500 font-mono block truncate">
                          {peer.ips?.[0] || 'Unknown'}:{peer.web_port} • via {peer.discovery_method || 'multicast'}
                        </span>
                      </div>
                      {peer.trusted ? (
                        <span className="flex items-center gap-1 px-2 py-0.5 rounded text-[10px] font-bold bg-emerald-500/10 text-emerald-600 dark:text-emerald-400 border border-emerald-500/20 shrink-0">
                          <ShieldCheck size={11} /> Paired
                        </span>
                      ) : (
                        <span className="px-2 py-0.5 rounded text-[10px] font-bold bg-surface-200 dark:bg-surface-800 text-surface-600 dark:text-surface-400 shrink-0">
                          Node
                        </span>
                      )}
                    </div>

                    <div className="flex flex-wrap items-center gap-2 pt-2 border-t border-surface-200 dark:border-surface-800/80">
                      {peer.urls?.[0] && (
                        <a
                          href={peer.urls[0]}
                          target="_blank"
                          rel="noopener noreferrer"
                          className="flex-1 py-1.5 rounded-lg border border-emerald-500/30 text-emerald-600 dark:text-emerald-400 hover:bg-emerald-500/10 text-xs font-medium flex items-center justify-center gap-1"
                        >
                          <ExternalLink size={12} /> Open Node
                        </a>
                      )}
                      <button
                        onClick={() => setPushTarget({ name: peer.name, deviceId: peer.device_id })}
                        className="flex-1 py-1.5 rounded-lg border border-surface-300 dark:border-surface-700 hover:bg-surface-200 dark:hover:bg-surface-800 text-xs font-medium flex items-center justify-center gap-1"
                      >
                        <Clipboard size={12} /> Push Text
                      </button>
                      {!peer.trusted && (
                        <button
                          onClick={() => handleStartPairing(peer)}
                          className="flex-1 py-1.5 rounded-lg bg-surface-900 text-white dark:bg-surface-100 dark:text-surface-900 text-xs font-medium flex items-center justify-center gap-1"
                        >
                          <Key size={12} /> Pair
                        </button>
                      )}
                    </div>
                  </div>
                ))}
              </div>
            )}
          </div>
        </div>
      </div>

      {/* Right Col: Ephemeral LAN Chat */}
      <div className="space-y-4">
        <div className="p-5 rounded-xl border border-surface-200 dark:border-surface-800 bg-white dark:bg-surface-900 flex flex-col h-[580px]">
          <div className="flex items-center justify-between pb-3 border-b border-surface-200 dark:border-surface-800">
            <div className="flex items-center gap-2">
              <MessageSquare size={16} className="text-emerald-500" />
              <h3 className="font-bold text-sm">LAN Group Chat</h3>
            </div>
            <select
              value={chatChannel}
              onChange={(e) => setChatChannel(e.target.value)}
              className="px-2 py-1 text-xs rounded border border-surface-300 dark:border-surface-700 bg-surface-50 dark:bg-surface-950 font-mono"
            >
              <option value="general"># general</option>
              <option value="transfers"># transfers</option>
              <option value="devops"># devops</option>
            </select>
          </div>

          <div className="flex-1 overflow-y-auto py-3 space-y-3">
            {messages.length === 0 ? (
              <div className="py-12 text-center text-xs text-surface-400 font-mono">
                No chat messages in #{chatChannel} yet.
              </div>
            ) : (
              messages.map((m) => (
                <div
                  key={m.id}
                  className="p-2.5 rounded-lg border border-surface-200 dark:border-surface-800 bg-surface-50 dark:bg-surface-950 space-y-1"
                >
                  <div className="flex items-center justify-between text-[11px] font-mono">
                    <span className="font-bold text-emerald-600 dark:text-emerald-400">{m.sender_name}</span>
                    <span className="text-surface-400 text-[10px]">
                      {new Date(m.created_at * 1000).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}
                    </span>
                  </div>
                  <p className="text-xs text-surface-800 dark:text-surface-200 break-words">{m.text}</p>
                </div>
              ))
            )}
            <div ref={chatEndRef} />
          </div>

          <form onSubmit={handleSendChatMessage} className="pt-3 border-t border-surface-200 dark:border-surface-800 flex gap-2">
            <input
              type="text"
              placeholder={`Message #${chatChannel}...`}
              value={chatInput}
              onChange={(e) => setChatInput(e.target.value)}
              className="flex-1 px-3 py-1.5 text-xs rounded-lg border border-surface-300 dark:border-surface-700 bg-surface-50 dark:bg-surface-950 focus:outline-none focus:border-emerald-500"
            />
            <button type="submit" className="p-2 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white transition-colors">
              <Send size={14} />
            </button>
          </form>
        </div>
      </div>

      {/* Modal: Directional Clipboard Push */}
      {pushTarget && (
        <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/60 backdrop-blur-sm">
          <form
            onSubmit={handlePushClipboard}
            className="bg-white dark:bg-surface-900 border border-surface-200 dark:border-surface-800 rounded-2xl p-6 max-w-sm w-full space-y-4 shadow-2xl"
          >
            <h3 className="font-bold text-base">Direct Clipboard Push</h3>
            <p className="text-xs text-surface-500">Transmit text directly to &quot;{pushTarget.name}&quot;.</p>
            <textarea
              required
              rows={4}
              placeholder="Enter text or token to push..."
              value={pushText}
              onChange={(e) => setPushText(e.target.value)}
              className="w-full p-2.5 text-xs rounded-lg border border-surface-300 dark:border-surface-700 bg-surface-50 dark:bg-surface-950 font-mono focus:outline-none focus:border-emerald-500"
            />
            <div className="flex gap-2">
              <button
                type="button"
                onClick={() => setPushTarget(null)}
                className="flex-1 py-2 rounded-lg border border-surface-300 dark:border-surface-700 text-xs font-medium"
              >
                Cancel
              </button>
              <button type="submit" className="flex-1 py-2 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white font-semibold text-xs">
                Push Text
              </button>
            </div>
          </form>
        </div>
      )}

      {/* Modal: One-to-One Direct Chat */}
      {directChatTarget && (
        <OneToOneChatModal
          target={directChatTarget}
          myId={auth?.user?.id || 'gst_local'}
          myName={auth?.user?.display_name || auth?.user?.username || 'Local Peer'}
          onClose={() => setDirectChatTarget(null)}
        />
      )}

      {/* Modal: SAS Pairing Handshake */}
      {pairingDevice && pairingPin && (
        <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/60 backdrop-blur-sm">
          <div className="bg-white dark:bg-surface-900 border border-surface-200 dark:border-surface-800 rounded-2xl p-6 max-w-sm w-full space-y-4 shadow-2xl text-center">
            <h3 className="font-bold text-base">SAS Cryptographic Pairing</h3>
            <p className="text-xs text-surface-500">
              Confirm this 4-digit SAS code out-of-band with &quot;{pairingDevice.name}&quot;:
            </p>
            <div className="py-4 rounded-xl bg-emerald-500/10 border border-emerald-500/20 text-3xl font-extrabold tracking-widest text-emerald-600 dark:text-emerald-400 font-mono">
              {pairingPin}
            </div>
            <div className="space-y-2 text-left">
              <label className="text-xs font-medium text-surface-600 dark:text-surface-400">Confirm SAS PIN</label>
              <input
                type="text"
                maxLength={4}
                placeholder="4-digit PIN"
                value={verifyPinInput}
                onChange={(e) => setVerifyPinInput(e.target.value)}
                className="w-full px-3 py-1.5 text-center text-sm font-bold font-mono tracking-widest rounded-lg border border-surface-300 dark:border-surface-700 bg-surface-50 dark:bg-surface-950"
              />
            </div>
            <div className="flex gap-2 pt-2">
              <button
                type="button"
                onClick={() => setPairingDevice(null)}
                className="flex-1 py-2 rounded-lg border border-surface-300 dark:border-surface-700 text-xs font-medium"
              >
                Cancel
              </button>
              <button onClick={handleVerifyPairing} className="flex-1 py-2 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white font-semibold text-xs">
                Verify &amp; Trust
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
};
