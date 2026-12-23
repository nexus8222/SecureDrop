import {
  AuthStatus,
  ShareItem,
  PeerDevice,
  OnlineDevice,
  DiscoveryInterface,
  GalleryMediaItem,
  FriendContact,
  V3Telemetry,
  DirectDropFile,
  ResumableTurboSession,
  ArchiveEntry,
  SwarmItem,
  SyncFolder,
  ClipboardImageItem,
  GroupItem,
  GroupMember,
  CollabRoom,
  ChatMessage,
  ClipboardItem,
  DirectShareInboxItem,
  ChunksStatusResponse,
} from './types';

const BASE_URL = '';

async function fetchJson<T>(url: string, options: RequestInit = {}): Promise<T> {
  const headers = new Headers(options.headers || {});
  if (!headers.has('Content-Type') && !(options.body instanceof FormData)) {
    headers.set('Content-Type', 'application/json');
  }

  const res = await fetch(`${BASE_URL}${url}`, {
    ...options,
    headers,
    credentials: 'include',
  });

  if (!res.ok) {
    let errorDetail = `HTTP ${res.status}: ${res.statusText}`;
    try {
      const errJson = await res.json();
      if (errJson && errJson.detail) {
        errorDetail = typeof errJson.detail === 'string' ? errJson.detail : JSON.stringify(errJson.detail);
      }
    } catch {
      // ignore
    }
    throw new Error(errorDetail);
  }

  return res.json();
}

// Local Zero-Knowledge Key Vault (keeps E2EE keys strictly in the browser, never on the server)
export function saveLocalShareKey(token: string, rawKeyB64: string): void {
  try {
    const raw = localStorage.getItem('sd_e2ee_keys') || '{}';
    const map = JSON.parse(raw);
    map[token] = rawKeyB64;
    // Keep most recent 100 keys
    const entries = Object.entries(map).slice(-100);
    localStorage.setItem('sd_e2ee_keys', JSON.stringify(Object.fromEntries(entries)));
  } catch {}
}

export function getLocalShareKey(token: string): string | undefined {
  try {
    const raw = localStorage.getItem('sd_e2ee_keys') || '{}';
    const map = JSON.parse(raw);
    return map[token];
  } catch {
    return undefined;
  }
}

export const api = {
  // Auth
  getAuthStatus: () => fetchJson<AuthStatus>('/api/auth/status'),
  getAuthMe: () => fetchJson<{ authenticated: boolean; user: any }>('/api/auth/me'),
  getGuestId: () => fetchJson<any>('/api/auth/guest-id'),
  login: (data: { username?: string; password: string }) =>
    fetchJson<{ ok: boolean; role: string; user: any }>('/api/auth/login', {
      method: 'POST',
      body: JSON.stringify(data),
    }),
  register: (data: { username: string; password: string; display_name?: string }) =>
    fetchJson<{ ok: boolean; role: string; user: any }>('/api/auth/register', {
      method: 'POST',
      body: JSON.stringify(data),
    }),
  logout: () => fetchJson<{ ok: boolean; role: string }>('/api/auth/logout', { method: 'POST' }),
  setup: (password: string) =>
    fetchJson<{ ok: boolean; role: string }>('/api/auth/setup', {
      method: 'POST',
      body: JSON.stringify({ password }),
    }),

  // Shares
  createShare: (data: any) =>
    fetchJson<{ ok: boolean; token: string; pin: string; upload_token: string; encryption_mode: string }>('/api/shares', {
      method: 'POST',
      body: JSON.stringify(data),
    }),
  registerFile: (token: string, fileData: any, uploadToken?: string) =>
    fetchJson<{ ok: boolean; file_id: string }>(`/api/shares/${token}/files`, {
      method: 'POST',
      headers: uploadToken ? { 'x-upload-token': uploadToken } : {},
      body: JSON.stringify(fileData),
    }),
  getChunksStatus: (token: string, uploadToken?: string, ticket?: string) =>
    fetchJson<ChunksStatusResponse>(
      `/api/shares/${token}/chunks-status${ticket ? `?ticket=${encodeURIComponent(ticket)}` : ''}`,
      { headers: uploadToken ? { 'x-upload-token': uploadToken } : {} }
    ),
  saveManifest: (token: string, manifest: any, uploadToken?: string) =>
    fetchJson<{ ok: boolean }>(`/api/shares/${token}/manifest`, {
      method: 'POST',
      headers: uploadToken ? { 'x-upload-token': uploadToken } : {},
      body: JSON.stringify({ manifest }),
    }),
  getManifest: (token: string, ticket?: string) =>
    fetchJson<{ token: string; manifest: any }>(
      `/api/shares/${token}/manifest${ticket ? `?ticket=${encodeURIComponent(ticket)}` : ''}`
    ),
  listMyShares: (tokens?: string[]) =>
    fetchJson<{ shares: ShareItem[] }>(`/api/shares?${tokens && tokens.length ? `tokens=${tokens.join(',')}` : ''}`),
  getShareMeta: (token: string, ticket?: string) =>
    fetchJson<ShareItem>(`/api/shares/${token}${ticket ? `?ticket=${encodeURIComponent(ticket)}` : ''}`),
  getShareByPin: (pin: string) => fetchJson<ShareItem>(`/api/shares/by-pin/${encodeURIComponent(pin)}`),
  unlockShare: (token: string, data: { device_id?: string; device_name?: string; password?: string }) =>
    fetchJson<any>(`/api/shares/${token}/unlock`, {
      method: 'POST',
      body: JSON.stringify(data),
    }),
  deleteShare: (token: string, uploadToken?: string) =>
    fetchJson<{ ok: boolean }>(`/api/shares/${token}`, {
      method: 'DELETE',
      headers: uploadToken ? { 'x-upload-token': uploadToken } : {},
    }),
  downloadComplete: (token: string, ticket?: string) =>
    fetchJson<{ ok: boolean; downloads: number }>(
      `/api/shares/${token}/download-complete${ticket ? `?ticket=${encodeURIComponent(ticket)}` : ''}`,
      { method: 'POST' }
    ),
  getGallery: () => fetchJson<{ items: GalleryMediaItem[] }>('/api/gallery'),

  // Groups & Direct Sharing
  listGroups: () => fetchJson<{ groups: GroupItem[] }>('/api/groups'),
  createGroup: (name: string, description?: string) =>
    fetchJson<{ ok: boolean; group_id: string; name: string }>('/api/groups', {
      method: 'POST',
      body: JSON.stringify({ name, description }),
    }),
  listGroupMembers: (groupId: string) =>
    fetchJson<{ members: GroupMember[] }>(`/api/groups/${groupId}/members`),
  addGroupMember: (groupId: string, username: string, role = 'member') =>
    fetchJson<{ ok: boolean; user_id: string; username: string }>(`/api/groups/${groupId}/members`, {
      method: 'POST',
      body: JSON.stringify({ username, role }),
    }),
  removeGroupMember: (groupId: string, userId: string) =>
    fetchJson<{ ok: boolean }>(`/api/groups/${groupId}/members/${userId}`, { method: 'DELETE' }),
  searchUsers: (q: string) => fetchJson<{ users: any[] }>(`/api/users/search?q=${encodeURIComponent(q)}`),
  createDirectShare: (shareToken: string, groupId?: string, recipientUsernames?: string[]) =>
    fetchJson<{ ok: boolean; recipients_count: number }>('/api/shares/direct', {
      method: 'POST',
      body: JSON.stringify({
        share_token: shareToken,
        group_id: groupId || null,
        recipient_usernames: recipientUsernames || [],
      }),
    }),
  listDirectInbox: () => fetchJson<{ shares: DirectShareInboxItem[] }>('/api/shares/direct/inbox'),

  // Collaborative Rooms
  listRooms: () => fetchJson<{ rooms: CollabRoom[] }>('/api/rooms'),
  createRoom: (name: string, pin?: string, expiresSeconds = 86400) =>
    fetchJson<{ ok: boolean; room_id: string; name: string }>('/api/rooms', {
      method: 'POST',
      body: JSON.stringify({ name, pin: pin || null, expires_seconds: expiresSeconds }),
    }),
  getRoom: (roomId: string, pin?: string) =>
    fetchJson<CollabRoom>(`/api/rooms/${roomId}${pin ? `?pin=${encodeURIComponent(pin)}` : ''}`),
  addRoomItem: (roomId: string, shareToken: string, senderName?: string, pin?: string) =>
    fetchJson<{ ok: boolean; item_id: string }>(`/api/rooms/${roomId}/items`, {
      method: 'POST',
      body: JSON.stringify({ share_token: shareToken, sender_name: senderName || null, pin: pin || null }),
    }),
  deleteRoom: (roomId: string) =>
    fetchJson<{ ok: boolean; deleted: string }>(`/api/rooms/${roomId}`, { method: 'DELETE' }),

  // Ephemeral Chat
  getChat: (channel: string) => fetchJson<{ messages: ChatMessage[] }>(`/api/chat/${encodeURIComponent(channel)}`),
  sendChat: (channel: string, text: string, senderName?: string) =>
    fetchJson<{ ok: boolean; message: ChatMessage }>(`/api/chat/${encodeURIComponent(channel)}`, {
      method: 'POST',
      body: JSON.stringify({ text, sender_name: senderName || null }),
    }),

  // Directional Clipboard Push & Network Shared Clipboard
  listClipboard: () => fetchJson<{ items: ClipboardItem[] }>('/api/clipboard'),
  createClipboard: (data: {
    text: string;
    expires_seconds?: number;
    password?: string;
    share_mode: 'public' | 'group' | 'direct';
    group_id?: string;
    recipient_usernames?: string[];
  }) =>
    fetchJson<{
      ok: boolean;
      clipboard_id: string;
      token: string;
      pin: string;
      text: string;
      item: ClipboardItem;
    }>('/api/clipboard', {
      method: 'POST',
      body: JSON.stringify(data),
    }),
  pushClipboard: (text: string, targetDeviceId?: string, targetUsername?: string) =>
    fetchJson<{ ok: boolean; id: string; item?: ClipboardItem }>('/api/clipboard/push', {
      method: 'POST',
      body: JSON.stringify({ text, target_device_id: targetDeviceId, target_username: targetUsername }),
    }),
  getClipboardItem: (cid: string) => fetchJson<{ item: ClipboardItem }>(`/api/clipboard/${cid}`),
  deleteClipboardItem: (cid: string) => fetchJson<{ ok: boolean }>(`/api/clipboard/${cid}`, { method: 'DELETE' }),

  // LAN Radar, mDNS, Active Subnet Scan & Live Nearby Presence
  listPeers: () => fetchJson<{ peers: PeerDevice[] }>('/api/discovery/peers'),
  listOnlineDevices: (clientId?: string) =>
    fetchJson<{ devices: OnlineDevice[]; count: number }>(
      `/api/discovery/online${clientId ? `?client_id=${encodeURIComponent(clientId)}` : ''}`
    ),
  getDiscoveryInterfaces: () =>
    fetchJson<{ interfaces: DiscoveryInterface[]; protocols: string[]; tls: boolean }>('/api/discovery/interfaces'),
  probePeers: () => fetchJson<{ ok: boolean; message: string }>('/api/discovery/probe', { method: 'POST' }),
  scanSubnet: () =>
    fetchJson<{ ok: boolean; status: string; scanned_hosts: number; discovered: number }>('/api/discovery/scan', {
      method: 'POST',
    }),
  getVisibility: () => fetchJson<{ visibility: 'everyone' | 'contacts' | 'hidden' }>('/api/user/visibility'),
  setVisibility: (visibility: 'everyone' | 'contacts' | 'hidden') =>
    fetchJson<{ ok: boolean; visibility: string }>('/api/user/visibility', {
      method: 'POST',
      body: JSON.stringify({ visibility }),
    }),
  pairRequest: (targetDeviceId: string) =>
    fetchJson<{ ok: boolean; request_id: string; pin: string }>('/api/peers/pair/request', {
      method: 'POST',
      body: JSON.stringify({ target_device_id: targetDeviceId }),
    }),
  pairVerify: (requestId: string, pin: string) =>
    fetchJson<{ ok: boolean; message: string }>('/api/peers/pair/verify', {
      method: 'POST',
      body: JSON.stringify({ request_id: requestId, pin }),
    }),

  // Permanent Friends & Contacts
  listFriends: () =>
    fetchJson<{ friends: FriendContact[]; incoming: FriendContact[]; outgoing: FriendContact[] }>('/api/friends'),
  sendFriendRequest: (data: { target_user_id?: string; target_username?: string; target_display_name?: string }) =>
    fetchJson<{ ok: boolean; status: string; request_id: string; message?: string }>('/api/friends/request', {
      method: 'POST',
      body: JSON.stringify(data),
    }),
  respondFriendRequest: (requestId: string, decision: 'accept' | 'decline') =>
    fetchJson<{ ok: boolean; status: string }>(`/api/friends/${requestId}/respond`, {
      method: 'POST',
      body: JSON.stringify({ decision }),
    }),
  removeFriend: (friendUserId: string) =>
    fetchJson<{ ok: boolean }>(`/api/friends/${encodeURIComponent(friendUserId)}`, { method: 'DELETE' }),

  // Turbo Direct-to-Host Kernel TCP Streaming Engine (50-115+ MB/s, Zero Browser RAM)
  // Optional baseUrl lets you blast directly to ANY discovered SecureDrop host on your LAN!
  turboInit: (data: { filename: string; size: number; chunk_size: number; mime?: string }, baseUrl = '') =>
    fetchJson<{ ok: boolean; transfer_id: string; upload_token: string; filename: string; saved_dir: string }>(
      `${baseUrl}/api/turbo/init`,
      { method: 'POST', body: JSON.stringify(data) }
    ),
  turboComplete: (transferId: string, uploadToken: string, baseUrl = '') =>
    fetchJson<{ ok: boolean; filename: string; saved_path: string; avg_speed_bps: number }>(
      `${baseUrl}/api/turbo/${transferId}/complete`,
      { method: 'POST', headers: { 'x-upload-token': uploadToken } }
    ),
  turboCancel: (transferId: string, uploadToken: string, baseUrl = '') =>
    fetchJson<{ ok: boolean }>(`${baseUrl}/api/turbo/${transferId}`, {
      method: 'DELETE',
      headers: { 'x-upload-token': uploadToken },
    }),

  // Live Zero-Disk TCP Pipe Relay (Any Device A -> Any Device B via ~16MB RAM Ring)
  pipeCreate: (data: { target_client_id: string; filename: string; size: number; mime?: string; chunk_size?: number }) =>
    fetchJson<{ ok: boolean; pipe_id: string; push_token: string; chunk_size: number; chunk_count: number }>(
      '/api/pipe/create',
      { method: 'POST', body: JSON.stringify(data) }
    ),
  pipeReject: (pipeId: string) =>
    fetchJson<{ ok: boolean }>(`/api/pipe/${pipeId}/reject`, { method: 'POST' }),
  pipeCancel: (pipeId: string, pushToken: string) =>
    fetchJson<{ ok: boolean }>(`/api/pipe/${pipeId}`, {
      method: 'DELETE',
      headers: { 'x-upload-token': pushToken },
    }),

  // v3.0 Apex APIs
  v3Telemetry: () => fetchJson<V3Telemetry>('/api/v3/telemetry'),
  turboV3Resume: (
    data: {
      filename: string;
      size: number;
      chunk_size: number;
      fingerprint?: string;
      mime?: string;
      compress?: boolean;
      e2ee?: boolean;
    },
    baseUrl = ''
  ) =>
    fetchJson<{
      ok: boolean;
      resumed: boolean;
      transfer_id: string;
      upload_token: string;
      filename: string;
      chunk_size: number;
      chunk_count: number;
      completed_chunks: number[];
      missing_chunks: number[];
      bytes_done: number;
      auto_compress?: boolean;
    }>(`${baseUrl}/api/v3/turbo/resume`, { method: 'POST', body: JSON.stringify(data) }),
  turboV3Complete: (transferId: string, uploadToken: string, baseUrl = '') =>
    fetchJson<{ ok: boolean; filename: string; saved_path: string; avg_speed_bps: number; merkle_root: string }>(
      `${baseUrl}/api/v3/turbo/${transferId}/complete`,
      { method: 'POST', headers: { 'x-upload-token': uploadToken } }
    ),
  turboV3Sessions: () =>
    fetchJson<{ resumable: ResumableTurboSession[]; files: DirectDropFile[]; dir: string }>('/api/v3/turbo/sessions'),
  turboV3DeleteFile: (filename: string) =>
    fetchJson<{ ok: boolean; deleted: string }>(`/api/v3/turbo/file/${encodeURIComponent(filename)}`, { method: 'DELETE' }),
  turboV3Merkle: (filename: string) =>
    fetchJson<{ ok: boolean; filename: string; algo: string; merkle_root: string; leaf_count: number }>(
      `/api/v3/turbo/file/${encodeURIComponent(filename)}/merkle`,
      { method: 'POST' }
    ),
  ramDropCreate: (data: { title?: string; text: string; ttl_seconds?: number; burn_after_read?: boolean }) =>
    fetchJson<{ ok: boolean; token: string; size: number; expires_at: number }>('/api/v3/ram-drop', {
      method: 'POST',
      body: JSON.stringify(data),
    }),
  ramDropRead: (token: string) =>
    fetchJson<{ ok: boolean; token: string; text: string; burned: boolean }>(`/api/v3/ram-drop/${encodeURIComponent(token)}`),
  swarmCreate: (filename: string, chunkSize = 4 * 1024 * 1024) =>
    fetchJson<{ ok: boolean; swarm_id: string; filename: string; size: number; chunk_count: number }>('/api/v3/swarm/create', {
      method: 'POST',
      body: JSON.stringify({ source_kind: 'direct_drop', filename, chunk_size: chunkSize }),
    }),
  swarmList: () => fetchJson<{ swarms: SwarmItem[] }>('/api/v3/swarm'),
  syncListFolders: () => fetchJson<{ folders: SyncFolder[] }>('/api/v3/sync/folders'),
  syncCreateFolder: (name: string, description = '') =>
    fetchJson<{ ok: boolean; folder_id: string; name: string }>('/api/v3/sync/folders', {
      method: 'POST',
      body: JSON.stringify({ name, description }),
    }),
  archiveList: (filename: string) =>
    fetchJson<{ ok: boolean; filename: string; entry_count: number; entries: ArchiveEntry[] }>(
      `/api/v3/archive/list?filename=${encodeURIComponent(filename)}`
    ),
  hotspotStatus: () => fetchJson<any>('/api/v3/hotspot/status'),
  hotspotEnable: (band = 'a', ssid?: string, password?: string) =>
    fetchJson<{ ok: boolean; ssid: string; password: string; band: string; qr_url: string }>('/api/v3/hotspot/enable', {
      method: 'POST',
      body: JSON.stringify({ band, ssid: ssid || undefined, password: password || undefined }),
    }),
  hotspotDisable: () => fetchJson<{ ok: boolean }>('/api/v3/hotspot/disable', { method: 'POST' }),
  getIdentity: (nonce?: string) =>
    fetchJson<{ algo: string; public_key_b64: string; fingerprint: string; signature_b64?: string }>(
      `/api/v3/identity${nonce ? `?nonce=${encodeURIComponent(nonce)}` : ''}`
    ),
  wormholeCreate: (senderPubkey: string, metadata: Record<string, any> = {}) =>
    fetchJson<{ ok: boolean; code: string; expires_at: number }>('/api/v3/wormhole/create', {
      method: 'POST',
      body: JSON.stringify({ sender_pubkey: senderPubkey, metadata }),
    }),
  wormholeGet: (code: string) => fetchJson<any>(`/api/v3/wormhole/${encodeURIComponent(code)}`),
  wormholeClaim: (code: string, receiverPubkey: string) =>
    fetchJson<any>('/api/v3/wormhole/claim', {
      method: 'POST',
      body: JSON.stringify({ code, receiver_pubkey: receiverPubkey }),
    }),
  clipboardImagePush: (filename: string, mime: string, dataB64: string) =>
    fetchJson<{ ok: boolean; id: string; url: string }>('/api/v3/clipboard/image', {
      method: 'POST',
      body: JSON.stringify({ filename, mime, data_b64: dataB64 }),
    }),
  clipboardImageList: () => fetchJson<{ images: ClipboardImageItem[] }>('/api/v3/clipboard/images'),
  casCheck: (casId: string, filename: string, size: number) =>
    fetchJson<{ hit: boolean; existing_filename?: string; saved_path?: string }>('/api/v3/cas/check', {
      method: 'POST',
      body: JSON.stringify({ cas_id: casId, filename, size }),
    }),
  casRegister: (casId: string, filename: string, size: number) =>
    fetchJson<{ ok: boolean }>('/api/v3/cas/register', {
      method: 'POST',
      body: JSON.stringify({ cas_id: casId, filename, size }),
    }),
  turboPreview: (filename: string) =>
    fetchJson<{ ok: boolean; kind: 'text' | 'media' | 'binary'; filename: string; size: number; mime?: string; url?: string; truncated?: boolean; content?: string }>(
      `/api/v3/turbo/preview/${encodeURIComponent(filename)}`
    ),
  ramDropUploadFile: (file: File) =>
    fetchJson<{ ok: boolean; token: string; filename: string; size: number }>(
      `/api/v3/ram-drop/upload?filename=${encodeURIComponent(file.name)}`,
      { method: 'POST', body: file, headers: { 'Content-Type': 'application/octet-stream' } }
    ),

  // Admin Cockpit & Modals (Paginated 25 / 100 / 200)
  adminGetUsers: (page = 1, limit = 25, search?: string) =>
    fetchJson<any>(`/api/admin/users?page=${page}&limit=${limit}${search ? `&search=${encodeURIComponent(search)}` : ''}`),
  adminUpdateUserRole: (userId: string, role?: string, status?: string) =>
    fetchJson<any>(`/api/admin/users/${userId}/role`, {
      method: 'PUT',
      body: JSON.stringify({ role, status }),
    }),
  adminDeleteUser: (userId: string) => fetchJson<any>(`/api/admin/users/${userId}`, { method: 'DELETE' }),
  adminGetStorageAudit: (page = 1, limit = 25, search?: string) =>
    fetchJson<any>(`/api/storage/shares?page=${page}&limit=${limit}${search ? `&search=${encodeURIComponent(search)}` : ''}`),
  adminDeleteShare: (token: string) => fetchJson<any>(`/api/storage/shares/${token}`, { method: 'DELETE' }),
  adminClearStorage: () => fetchJson<any>('/api/storage/all', { method: 'DELETE' }),
  adminGetStorageOverview: () => fetchJson<any>('/api/storage/overview'),
  adminGetAuditLogs: (page = 1, limit = 25) => fetchJson<any>(`/api/history?page=${page}&limit=${limit}`),
  adminGetNodePulls: (page = 1, limit = 25) => fetchJson<any>(`/api/jobs?page=${page}&limit=${limit}`),
  adminListApprovals: (history = false) => fetchJson<any>(`/api/approvals?history=${history}`),
  adminDecideApproval: (approvalId: string, decision: 'accept' | 'reject') =>
    fetchJson<any>(`/api/approvals/${approvalId}/${decision}`, { method: 'POST' }),
};

export async function copyTextToClipboard(text: string): Promise<boolean> {
  if (typeof navigator !== 'undefined' && navigator.clipboard && navigator.clipboard.writeText) {
    try {
      await navigator.clipboard.writeText(text);
      return true;
    } catch {
      // Fallback for non-HTTPS LAN IPs
    }
  }
  try {
    const ta = document.createElement('textarea');
    ta.value = text;
    ta.style.position = 'fixed';
    ta.style.left = '-9999px';
    ta.style.top = '0';
    document.body.appendChild(ta);
    ta.focus();
    ta.select();
    const ok = document.execCommand('copy');
    document.body.removeChild(ta);
    return ok;
  } catch {
    return false;
  }
}

export function formatBytes(bytes?: number): string {
  if (!bytes || bytes <= 0) return '0 B';
  const k = 1024;
  const sizes = ['B', 'KB', 'MB', 'GB', 'TB'];
  const i = Math.min(sizes.length - 1, Math.floor(Math.log(bytes) / Math.log(k)));
  return parseFloat((bytes / Math.pow(k, i)).toFixed(i === 0 ? 0 : 1)) + ' ' + sizes[i];
}
