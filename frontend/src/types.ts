export interface UserProfile {
  id: string;
  username: string;
  display_name: string;
  role: 'admin' | 'member' | 'guest';
  status?: string;
  storage_quota_bytes?: number | null;
  storage_used_bytes?: number;
}

export interface AuthStatus {
  configured: boolean;
  role: 'admin' | 'member' | 'guest';
  is_admin: boolean;
  authenticated: boolean;
  user: UserProfile;
  can_setup: boolean;
  guest_permissions: string[];
  admin_permissions: string[];
}

export interface FileItem {
  id: string;
  name: string;
  relative_path: string;
  size: number;
  mime: string;
  chunk_size: number;
  chunk_count: number;
  compression: string;
  file_sha256?: string;
  uploaded_chunks?: number;
  uploaded_bytes?: number;
}

export interface ShareItem {
  token: string;
  pin: string;
  title: string;
  mode: string;
  encryption_mode?: 'browser-aes-gcm' | 'server-aes-gcm-compat' | string;
  created_at: number;
  expires_at?: number | null;
  status: string;
  locked?: boolean;
  requires_password?: boolean;
  requires_approval?: boolean;
  downloads: number;
  max_downloads?: number;
  is_owner?: boolean;
  can_delete?: boolean;
  admin_audit_only?: boolean;
  file_count?: number;
  total_size?: number;
  stored_size?: number;
  files?: FileItem[];
  clipboard?: {
    id: string;
    text: string;
    char_count: number;
    line_count: number;
    created_at: number;
    expires_at?: number | null;
  } | null;
  meta?: Record<string, any>;
}

export interface PeerDevice {
  device_id: string;
  name: string;
  ips: string[];
  urls: string[];
  tcp_addresses?: string[];
  web_port: number;
  tcp_port: number;
  last_seen: number;
  trusted: boolean | number;
  blocked: boolean | number;
  fingerprint?: string;
  visibility?: 'everyone' | 'contacts' | 'hidden';
  discovery_method?: string;
  version?: string;
  tls?: boolean;
}

export interface OnlineDevice {
  client_id: string;
  user_id: string;
  username: string;
  display_name: string;
  role: 'admin' | 'member' | 'guest' | string;
  device_type: string;
  browser: string;
  ip: string;
  connected_at: number;
  is_self: boolean;
}

export interface DiscoveryInterface {
  name: string;
  ip: string;
  prefixlen: number;
  broadcast: string;
  network: string;
  is_virtual: boolean;
}

export interface GalleryMediaItem {
  share_token: string;
  share_title: string;
  file_id: string;
  name: string;
  size: number;
  mime: string;
  encryption_mode: string;
  created_at: number;
}

export interface GroupItem {
  id: string;
  name: string;
  description?: string;
  created_by?: string;
  created_at: number;
  member_count?: number;
}

export interface GroupMember {
  id: string;
  username: string;
  display_name: string;
  user_role: string;
  group_role: string;
  joined_at: number;
}

export interface CollabRoom {
  id: string;
  name: string;
  has_pin?: boolean;
  host_user_id?: string;
  created_at: number;
  expires_at?: number | null;
  item_count?: number;
  items?: RoomItem[];
}

export interface RoomItem {
  id: string;
  share_token: string;
  sender_name: string;
  created_at: number;
  title?: string;
  share_pin?: string;
  status?: string;
}

export interface ChatMessage {
  id: string;
  channel: string;
  sender_id: string;
  sender_name: string;
  text: string;
  created_at: number;
}

export interface ClipboardItem {
  id: string;
  text: string;
  created_at: number;
  expires_at?: number | null;
  owner_user_id?: string | null;
  sender_name?: string;
  share_mode?: 'public' | 'group' | 'direct';
  group_id?: string | null;
  group_name?: string | null;
  target_usernames?: string[];
  share_token?: string | null;
  pin?: string | null;
  is_owner?: boolean;
  can_delete?: boolean;
  requires_password?: boolean;
}

export interface DirectShareInboxItem {
  direct_share_id: string;
  shared_at: number;
  share_status: string;
  token: string;
  pin: string;
  title: string;
  mode: string;
  sender_name: string;
  group_name?: string | null;
}

export interface ChunksStatusResponse {
  token: string;
  status: string;
  files: {
    file_id: string;
    name: string;
    size: number;
    chunk_size: number;
    chunk_count: number;
    uploaded_count: number;
    uploaded_indices: number[];
    missing_indices: number[];
    is_complete: boolean;
  }[];
}

export interface P2PFileOffer {
  transfer_id: string;
  from_client_id: string;
  from_name: string;
  from_device: string;
  files: { name: string; size: number; mime: string }[];
  total_size: number;
}

export interface PipeOffer {
  pipe_id: string;
  pull_token: string;
  from_name: string;
  filename: string;
  size: number;
  mime: string;
}

export interface FriendContact {
  id: string;
  user_id: string;
  username: string;
  display_name: string;
  role: string;
  status: 'pending' | 'accepted' | 'declined' | string;
  online: boolean;
  client_id?: string | null;
  device_type?: string | null;
  browser?: string | null;
  created_at: number;
  updated_at: number;
}

export interface FloatingNotification {
  id: string;
  kind: 'chat' | 'friend_request' | 'friend_accepted' | 'clipboard_image';
  title: string;
  body: string;
  timestamp: number;
  // For chat notifications
  channel?: string;
  senderId?: string;
  senderName?: string;
  isDirect?: boolean;
  // For friend requests
  requestId?: string;
  fromUserId?: string;
  // For clipboard images
  imageUrl?: string;
}

export interface ClipboardImageItem {
  id: string;
  filename: string;
  mime: string;
  size: number;
  sender_name: string;
  url: string;
  created_at: number;
}

export interface V3Telemetry {
  version: string;
  crypto: {
    hash_backend: string;
    kdf_backend: string;
    ed25519: boolean;
    x25519_hkdf: boolean;
    aes_256_gcm: boolean;
    lz4_available: boolean;
    zstd_available: boolean;
    default_compression: string;
  };
  node_fingerprint: string;
  resumable_sessions: number;
  direct_drops_count: number;
  ram_drops_active: number;
  ram_bytes_used: number;
  ram_bytes_limit: number;
  active_swarms: number;
  active_wormholes: number;
  clipboard_images: number;
  network: {
    wifi_iface: string | null;
    ssid: string | null;
    frequency_ghz: number | null;
    link_mbps: number | null;
    power_save: boolean | null;
    has_ethernet: boolean;
    hotspot_active: boolean;
    hotspot_ssid: string | null;
    recommended_streams: number;
    recommended_chunk_mb: number;
    hint: string;
  };
}

export interface DirectDropFile {
  filename: string;
  size: number;
  modified_at: number;
  is_archive: boolean;
  mime: string;
}

export interface ResumableTurboSession {
  transfer_id: string;
  filename: string;
  size: number;
  completed_count: number;
  chunk_count: number;
  updated_at: number;
}

export interface ArchiveEntry {
  name: string;
  size: number;
  compressed_size: number;
  is_dir: boolean;
}

export interface SwarmItem {
  swarm_id: string;
  filename: string;
  size: number;
  chunk_size: number;
  chunk_count: number;
  peer_count: number;
}

export interface SyncFolder {
  id: string;
  name: string;
  description: string;
  file_count: number;
  total_size: number;
  created_at: number;
}
