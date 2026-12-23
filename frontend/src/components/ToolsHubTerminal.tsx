import React, { useState, useEffect, useRef, useCallback } from 'react';
import {
  Sparkles,
  Monitor,
  Camera,
  Image as ImageIcon,
  FolderArchive,
  Wifi,
  Share2,
  Flame,
  BellRing,
  ShieldCheck,
  RefreshCw,
  Download,
  Trash2,
  Plus,
  Copy,
  Check,
  FolderSync,
  X,
  StopCircle,
  Hash,
  Eye,
  Upload,
  Zap,
} from 'lucide-react';
import { api, copyTextToClipboard, formatBytes } from '../api';
import { parallelRangeDownload } from '../e2ee';
import {
  ArchiveEntry,
  AuthStatus,
  ClipboardImageItem,
  DirectDropFile,
  ResumableTurboSession,
  SwarmItem,
  SyncFolder,
  V3Telemetry,
} from '../types';
import { useWS } from '../ws';

interface ToolsHubProps {
  auth: AuthStatus | null;
}

export const ToolsHubTerminal: React.FC<ToolsHubProps> = ({ auth }) => {
  const { onlineDevices, send: sendWS, subscribe } = useWS();
  const nearby = onlineDevices.filter((d) => !d.is_self);
  const isAdmin = Boolean(auth?.is_admin || auth?.user?.role === 'admin');

  const [telemetry, setTelemetry] = useState<V3Telemetry | null>(null);
  const [drops, setDrops] = useState<DirectDropFile[]>([]);
  const [resumable, setResumable] = useState<ResumableTurboSession[]>([]);
  const [swarms, setSwarms] = useState<SwarmItem[]>([]);
  const [syncFolders, setSyncFolders] = useState<SyncFolder[]>([]);
  const [clipImages, setClipImages] = useState<ClipboardImageItem[]>([]);
  const [hotspotInfo, setHotspotInfo] = useState<any>(null);
  const [hotspotResult, setHotspotResult] = useState<{ ssid: string; password: string; qr_url: string } | null>(null);
  const [loading, setLoading] = useState(true);

  // Archive Explorer Modal
  const [archiveTarget, setArchiveTarget] = useState<string | null>(null);
  const [archiveEntries, setArchiveEntries] = useState<ArchiveEntry[]>([]);

  // RAM-Only Drop State
  const [ramText, setRamText] = useState('');
  const [ramToken, setRamToken] = useState<string | null>(null);
  const [ramBusy, setRamBusy] = useState(false);
  const [copiedId, setCopiedId] = useState<string | null>(null);

  // Preview Modal & Parallel Download Progress
  const [previewData, setPreviewData] = useState<{
    ok: boolean;
    kind: 'text' | 'media' | 'binary';
    filename: string;
    size: number;
    mime?: string;
    url?: string;
    truncated?: boolean;
    content?: string;
  } | null>(null);
  const [fastDlStatus, setFastDlStatus] = useState<{ filename: string; pct: number; speedBps: number } | null>(null);

  // Sync Folder Create
  const [newSyncName, setNewSyncName] = useState('');

  // Merkle Proof toast
  const [merkleResult, setMerkleResult] = useState<{ filename: string; algo: string; merkle_root: string } | null>(null);

  // Screen Cast Sender State
  const [castingTargetId, setCastingTargetId] = useState<string | null>(null);
  const castPcRef = useRef<RTCPeerConnection | null>(null);
  const castStreamRef = useRef<MediaStream | null>(null);

  // Continuity Camera received photo
  const [receivedPhoto, setReceivedPhoto] = useState<{ from: string; dataUrl: string } | null>(null);

  const loadAll = useCallback(async () => {
    setLoading(true);
    try {
      const [tel, ses, swm, sfd, imgs, hs] = await Promise.all([
        api.v3Telemetry().catch(() => null),
        api.turboV3Sessions().catch(() => ({ resumable: [], files: [], dir: '' })),
        api.swarmList().catch(() => ({ swarms: [] })),
        api.syncListFolders().catch(() => ({ folders: [] })),
        api.clipboardImageList().catch(() => ({ images: [] })),
        api.hotspotStatus().catch(() => null),
      ]);
      if (tel) setTelemetry(tel);
      setDrops(ses.files || []);
      setResumable(ses.resumable || []);
      setSwarms(swm.swarms || []);
      setSyncFolders(sfd.folders || []);
      setClipImages(imgs.images || []);
      setHotspotInfo(hs);
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    loadAll();
  }, [loadAll]);

  // Listen for clipboard images, camera photos, and screen-cast signaling
  useEffect(() => {
    return subscribe(async (msg) => {
      if (msg.type === 'clipboard_image_shared' && msg.image) {
        setClipImages((prev) => [msg.image, ...prev.filter((x) => x.id !== msg.image.id)]);
      } else if (msg.type === 'camera_photo' && msg.payload?.dataUrl) {
        setReceivedPhoto({ from: msg.from_name || 'Phone Camera', dataUrl: msg.payload.dataUrl });
      } else if (msg.type === 'cast_answer' && castPcRef.current && msg.payload) {
        await castPcRef.current.setRemoteDescription(new RTCSessionDescription(msg.payload));
      } else if (msg.type === 'cast_ice' && castPcRef.current && msg.payload) {
        try {
          await castPcRef.current.addIceCandidate(new RTCIceCandidate(msg.payload));
        } catch {}
      } else if (msg.type === 'turbo_completed') {
        loadAll();
      }
    });
  }, [subscribe, loadAll]);

  // Paste screenshot directly anywhere on Apex Lab to sync to all devices
  useEffect(() => {
    const onPaste = (e: ClipboardEvent) => {
      const items = e.clipboardData?.items;
      if (!items) return;
      for (const it of Array.from(items)) {
        if (it.type.startsWith('image/')) {
          const blob = it.getAsFile();
          if (!blob) continue;
          const reader = new FileReader();
          reader.onload = async () => {
            try {
              const dataUrl = String(reader.result || '');
              await api.clipboardImagePush(`screenshot_${Date.now()}.png`, blob.type, dataUrl);
            } catch (err: any) {
              alert(`Screenshot sync failed: ${err.message}`);
            }
          };
          reader.readAsDataURL(blob);
          e.preventDefault();
          break;
        }
      }
    };
    window.addEventListener('paste', onPaste);
    return () => window.removeEventListener('paste', onPaste);
  }, []);

  const stopScreenCast = () => {
    if (castingTargetId) {
      sendWS({ type: 'cast_stop', target_client_id: castingTargetId });
    }
    castStreamRef.current?.getTracks().forEach((t) => t.stop());
    castPcRef.current?.close();
    castStreamRef.current = null;
    castPcRef.current = null;
    setCastingTargetId(null);
  };

  const startScreenCast = async (targetClientId: string) => {
    try {
      if (!navigator.mediaDevices?.getDisplayMedia) {
        alert('Screen sharing requires HTTPS or localhost (Chrome/Edge/Firefox).');
        return;
      }
      const stream = await navigator.mediaDevices.getDisplayMedia({ video: true, audio: false });
      castStreamRef.current = stream;
      const pc = new RTCPeerConnection({ iceServers: [] });
      castPcRef.current = pc;
      stream.getTracks().forEach((t) => {
        t.onended = stopScreenCast;
        pc.addTrack(t, stream);
      });
      pc.onicecandidate = (ev) => {
        if (ev.candidate) {
          sendWS({ type: 'cast_ice', target_client_id: targetClientId, payload: ev.candidate });
        }
      };
      const offer = await pc.createOffer();
      await pc.setLocalDescription(offer);
      sendWS({ type: 'cast_offer', target_client_id: targetClientId, payload: offer });
      setCastingTargetId(targetClientId);
    } catch (err: any) {
      alert(`Screen Cast failed: ${err.message}`);
    }
  };

  const handleOpenArchive = async (filename: string) => {
    try {
      const res = await api.archiveList(filename);
      setArchiveTarget(filename);
      setArchiveEntries(res.entries || []);
    } catch (err: any) {
      alert(err.message || 'Could not inspect archive');
    }
  };

  const handleCreateRamDrop = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!ramText.trim()) return;
    setRamBusy(true);
    try {
      const res = await api.ramDropCreate({ title: 'Secret RAM Note', text: ramText.trim(), burn_after_read: true });
      setRamToken(res.token);
      setRamText('');
      loadAll();
    } catch (err: any) {
      alert(err.message || 'RAM Drop failed');
    } finally {
      setRamBusy(false);
    }
  };

  const handleRamFileUpload = async (file: File) => {
    setRamBusy(true);
    try {
      const res = await api.ramDropUploadFile(file);
      setRamToken(res.token);
      loadAll();
    } catch (err: any) {
      alert(err.message || 'Binary RAM upload failed');
    } finally {
      setRamBusy(false);
    }
  };

  const handlePreviewFile = async (filename: string) => {
    try {
      const res = await api.turboPreview(filename);
      setPreviewData(res);
    } catch (err: any) {
      alert(err.message || 'Preview failed');
    }
  };

  const handleFastDownload = async (d: DirectDropFile) => {
    setFastDlStatus({ filename: d.filename, pct: 0, speedBps: 0 });
    try {
      await parallelRangeDownload({
        url: `/api/v3/turbo/download/${encodeURIComponent(d.filename)}`,
        filename: d.filename,
        size: d.size,
        streams: 6,
        onProgress: (pct, speedBps) => setFastDlStatus({ filename: d.filename, pct, speedBps }),
      });
    } catch (err: any) {
      alert(err.message || 'Parallel download failed');
    } finally {
      setTimeout(() => setFastDlStatus(null), 1500);
    }
  };

  const handleSwarmDownload = async (sw: SwarmItem) => {
    const peerId = `br_${Math.random().toString(36).slice(2, 10)}`;
    setFastDlStatus({ filename: sw.filename, pct: 0, speedBps: 0 });
    const startTime = performance.now();
    let doneBytes = 0;
    try {
      await fetch(`/api/v3/swarm/${encodeURIComponent(sw.swarm_id)}/join`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ peer_id: peerId, peer_name: 'Browser Swarm Peer' }),
      });
      const parts: ArrayBuffer[] = new Array(sw.chunk_count);
      let cursor = 0;
      const workers = Math.min(6, Math.max(1, sw.chunk_count));
      await Promise.all(
        Array.from({ length: workers }, async () => {
          while (true) {
            const idx = cursor++;
            if (idx >= sw.chunk_count) break;
            const res = await fetch(`/api/v3/swarm/${encodeURIComponent(sw.swarm_id)}/chunk/${idx}`);
            if (!res.ok) throw new Error(`Swarm chunk ${idx} failed`);
            const buf = await res.arrayBuffer();
            parts[idx] = buf;
            doneBytes += buf.byteLength;
            fetch(`/api/v3/swarm/${encodeURIComponent(sw.swarm_id)}/have`, {
              method: 'POST',
              headers: { 'Content-Type': 'application/json' },
              body: JSON.stringify({ peer_id: peerId, chunk_indices: [idx] }),
            }).catch(() => {});
            const elapsed = Math.max((performance.now() - startTime) / 1000, 0.001);
            setFastDlStatus({
              filename: sw.filename,
              pct: sw.size ? Math.min(100, Math.round((doneBytes / sw.size) * 100)) : 100,
              speedBps: doneBytes / elapsed,
            });
          }
        })
      );
      const blob = new Blob(parts);
      const a = document.createElement('a');
      const objUrl = URL.createObjectURL(blob);
      a.href = objUrl;
      a.download = sw.filename;
      document.body.appendChild(a);
      a.click();
      document.body.removeChild(a);
      setTimeout(() => URL.revokeObjectURL(objUrl), 10000);
      loadAll();
    } catch (err: any) {
      alert(err.message || 'Swarm download failed');
    } finally {
      setTimeout(() => setFastDlStatus(null), 1500);
    }
  };

  const handleStartHotspot = async () => {
    try {
      const res = await api.hotspotEnable('a');
      setHotspotResult(res);
      loadAll();
    } catch (err: any) {
      alert(err.message || 'Could not enable Wi-Fi hotspot');
    }
  };

  const handleCreateSyncFolder = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!newSyncName.trim()) return;
    try {
      await api.syncCreateFolder(newSyncName.trim());
      setNewSyncName('');
      loadAll();
    } catch (err: any) {
      alert(err.message);
    }
  };

  const handleCopy = async (id: string, val: string) => {
    if (await copyTextToClipboard(val)) {
      setCopiedId(id);
      setTimeout(() => setCopiedId(null), 1500);
    }
  };

  return (
    <div className="space-y-6">
      {/* Header & Crypto/Network Telemetry Bar */}
      <div className="p-6 rounded-xl border border-surface-200 dark:border-surface-800 bg-white dark:bg-surface-900 space-y-4">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div>
            <h2 className="font-bold text-lg flex items-center gap-2">
              <Sparkles size={19} className="text-emerald-500" />
              Apex Lab — v3.0 Powerhouse Suite
            </h2>
            <p className="text-xs text-surface-500">
              Screen Cast, Continuity Camera, Clipboard Images, Archive Explorer, Swarming, Delta Sync, Hotspot Boost &amp; RAM-Only Drops.
            </p>
          </div>
          <button
            onClick={loadAll}
            className="flex items-center gap-1.5 px-3 py-1.5 rounded-lg border border-surface-300 dark:border-surface-700 text-xs font-medium hover:bg-surface-100 dark:hover:bg-surface-800"
          >
            <RefreshCw size={13} className={loading ? 'animate-spin' : ''} /> Refresh
          </button>
        </div>

        {telemetry && (
          <div className="grid grid-cols-2 lg:grid-cols-4 gap-3 text-xs font-mono">
            <div className="p-3 rounded-lg bg-surface-50 dark:bg-surface-950 border border-surface-200 dark:border-surface-800">
              <span className="text-surface-400 text-[10px] uppercase block">Ed25519 Identity</span>
              <span className="font-bold text-[11px] text-emerald-600 dark:text-emerald-400 break-all">
                {telemetry.node_fingerprint.slice(0, 19)}…
              </span>
            </div>
            <div className="p-3 rounded-lg bg-surface-50 dark:bg-surface-950 border border-surface-200 dark:border-surface-800">
              <span className="text-surface-400 text-[10px] uppercase block">Crypto / Codec</span>
              <span className="font-bold">
                {telemetry.crypto.hash_backend} • {telemetry.crypto.kdf_backend} • {telemetry.crypto.default_compression}
              </span>
            </div>
            <div className="p-3 rounded-lg bg-surface-50 dark:bg-surface-950 border border-surface-200 dark:border-surface-800">
              <span className="text-surface-400 text-[10px] uppercase block">Direct Drops / Swarms</span>
              <span className="font-bold">
                {telemetry.direct_drops_count} files • {telemetry.active_swarms} swarms
              </span>
            </div>
            <div className="p-3 rounded-lg bg-surface-50 dark:bg-surface-950 border border-surface-200 dark:border-surface-800">
              <span className="text-surface-400 text-[10px] uppercase block">RAM-Only Vault</span>
              <span className="font-bold">
                {telemetry.ram_drops_active} active ({formatBytes(telemetry.ram_bytes_used)})
              </span>
            </div>
          </div>
        )}

        {telemetry?.network?.hint && (
          <div className="p-3 rounded-lg border border-amber-500/25 bg-amber-500/10 text-xs flex items-center gap-2 text-amber-700 dark:text-amber-300">
            <Wifi size={14} className="shrink-0" />
            <span>{telemetry.network.hint}</span>
          </div>
        )}
      </div>

      {/* Grid of Power Tools */}
      <div className="grid grid-cols-1 lg:grid-cols-2 gap-6">
        {/* 1. Screen Cast, Continuity Camera & Find My Device */}
        <div className="p-5 rounded-xl border border-surface-200 dark:border-surface-800 bg-white dark:bg-surface-900 space-y-4">
          <div className="flex items-center justify-between">
            <h3 className="font-bold text-sm flex items-center gap-2">
              <Monitor size={16} className="text-blue-500" />
              Screen Cast, Camera &amp; Device Ping
            </h3>
            {castingTargetId && (
              <button
                onClick={stopScreenCast}
                className="px-2.5 py-1 rounded-lg bg-rose-600 text-white text-xs font-semibold flex items-center gap-1"
              >
                <StopCircle size={12} /> Stop Cast
              </button>
            )}
          </div>

          {nearby.length === 0 ? (
            <p className="text-xs text-surface-500 py-4 text-center border border-dashed border-surface-200 dark:border-surface-800 rounded-xl">
              Open SecureDrop on a phone or second laptop to mirror your screen, pull a phone camera photo, or ring the device.
            </p>
          ) : (
            <div className="space-y-2">
              {nearby.map((dev) => (
                <div
                  key={dev.client_id}
                  className="p-3 rounded-xl border border-surface-200 dark:border-surface-800 bg-surface-50 dark:bg-surface-950 flex flex-wrap items-center justify-between gap-2 text-xs"
                >
                  <div>
                    <div className="font-bold">{dev.display_name}</div>
                    <div className="text-[10px] font-mono text-surface-500">
                      {dev.device_type} • {dev.browser}
                    </div>
                  </div>
                  <div className="flex items-center gap-1.5">
                    <button
                      onClick={() => startScreenCast(dev.client_id)}
                      className="px-2.5 py-1 rounded-lg bg-blue-600 hover:bg-blue-700 text-white font-semibold flex items-center gap-1"
                      title="Mirror your screen directly via WebRTC"
                    >
                      <Monitor size={11} /> Cast
                    </button>
                    <button
                      onClick={() => sendWS({ type: 'camera_request', target_client_id: dev.client_id })}
                      className="px-2.5 py-1 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white font-semibold flex items-center gap-1"
                      title="Continuity Camera: prompt remote phone to snap and send a photo"
                    >
                      <Camera size={11} /> Photo
                    </button>
                    <button
                      onClick={() => sendWS({ type: 'device_ring', target_client_id: dev.client_id })}
                      className="px-2.5 py-1 rounded-lg border border-surface-300 dark:border-surface-700 hover:bg-surface-200 dark:hover:bg-surface-800 flex items-center gap-1"
                      title="Ring audible chime on target device"
                    >
                      <BellRing size={11} /> Ring
                    </button>
                  </div>
                </div>
              ))}
            </div>
          )}

          {receivedPhoto && (
            <div className="p-3 rounded-xl border border-emerald-500/30 bg-emerald-500/5 space-y-2">
              <div className="flex items-center justify-between text-xs">
                <span className="font-bold text-emerald-600 dark:text-emerald-400">
                  Continuity Photo from {receivedPhoto.from}
                </span>
                <button onClick={() => setReceivedPhoto(null)} className="text-surface-400 hover:text-surface-900">
                  <X size={14} />
                </button>
              </div>
              <img src={receivedPhoto.dataUrl} alt="Continuity capture" className="w-full max-h-60 object-contain rounded-lg bg-black" />
              <a
                href={receivedPhoto.dataUrl}
                download={`securedrop_photo_${Date.now()}.jpg`}
                className="inline-flex items-center gap-1 text-xs text-emerald-600 dark:text-emerald-400 font-semibold hover:underline"
              >
                <Download size={12} /> Save Photo
              </a>
            </div>
          )}
        </div>

        {/* 2. Live Clipboard Image Sync */}
        <div className="p-5 rounded-xl border border-surface-200 dark:border-surface-800 bg-white dark:bg-surface-900 space-y-4">
          <div className="flex items-center justify-between">
            <h3 className="font-bold text-sm flex items-center gap-2">
              <ImageIcon size={16} className="text-violet-500" />
              Live Clipboard Image Sync
            </h3>
            <label className="px-2.5 py-1 rounded-lg bg-violet-600 hover:bg-violet-700 text-white text-xs font-semibold cursor-pointer">
              Upload Screenshot
              <input
                type="file"
                accept="image/*"
                className="hidden"
                onChange={(e) => {
                  const f = e.target.files?.[0];
                  if (!f) return;
                  const reader = new FileReader();
                  reader.onload = () => api.clipboardImagePush(f.name, f.type || 'image/png', String(reader.result || ''));
                  reader.readAsDataURL(f);
                  e.target.value = '';
                }}
              />
            </label>
          </div>
          <p className="text-[11px] text-surface-500">
            Press <strong>Ctrl+V / Cmd+V</strong> with any screenshot copied to beam it instantly to all open LAN devices.
          </p>
          {clipImages.length === 0 ? (
            <div className="py-6 text-center text-xs text-surface-400 border border-dashed border-surface-200 dark:border-surface-800 rounded-xl">
              No synced screenshots yet.
            </div>
          ) : (
            <div className="grid grid-cols-2 gap-2 max-h-56 overflow-y-auto">
              {clipImages.map((img) => (
                <a
                  key={img.id}
                  href={img.url}
                  target="_blank"
                  rel="noopener noreferrer"
                  className="p-2 rounded-lg border border-surface-200 dark:border-surface-800 bg-surface-50 dark:bg-surface-950 space-y-1 hover:border-violet-500"
                >
                  <img src={img.url} alt={img.filename} className="w-full h-24 object-cover rounded" />
                  <div className="text-[10px] font-mono truncate">{img.sender_name} • {formatBytes(img.size)}</div>
                </a>
              ))}
            </div>
          )}
        </div>

        {/* 3. RAM-Only Ephemeral Drops (Zero SSD Touch) */}
        <div className="p-5 rounded-xl border border-surface-200 dark:border-surface-800 bg-white dark:bg-surface-900 space-y-4">
          <h3 className="font-bold text-sm flex items-center gap-2">
            <Flame size={16} className="text-rose-500" />
            RAM-Only Burn-After-Read Vault
          </h3>
          <p className="text-[11px] text-surface-500">
            Stored strictly in server RAM (never written to SSD) and destroyed immediately after a single read.
          </p>
          <form onSubmit={handleCreateRamDrop} className="space-y-2">
            <textarea
              rows={3}
              value={ramText}
              onChange={(e) => setRamText(e.target.value)}
              placeholder="Paste API key, password, or secret note..."
              className="w-full p-2.5 rounded-lg border border-surface-300 dark:border-surface-700 bg-surface-50 dark:bg-surface-950 text-xs font-mono"
            />
            <div className="flex flex-wrap items-center gap-2">
              <button
                type="submit"
                disabled={!ramText.trim() || ramBusy}
                className="px-3 py-1.5 rounded-lg bg-rose-600 hover:bg-rose-700 disabled:opacity-40 text-white text-xs font-semibold"
              >
                Create One-Time RAM Drop
              </button>
              <label className="px-3 py-1.5 rounded-lg border border-rose-500/40 text-rose-600 dark:text-rose-400 hover:bg-rose-500/10 text-xs font-semibold cursor-pointer inline-flex items-center gap-1.5">
                <Upload size={12} /> {ramBusy ? 'Uploading...' : 'RAM File (≤64 MB)'}
                <input
                  type="file"
                  className="hidden"
                  onChange={(e) => {
                    const f = e.target.files?.[0];
                    if (f) handleRamFileUpload(f);
                    e.target.value = '';
                  }}
                />
              </label>
            </div>
          </form>
          {ramToken && (
            <div className="p-3 rounded-lg border border-rose-500/30 bg-rose-500/10 flex flex-wrap items-center justify-between gap-2 text-xs font-mono">
              <span className="truncate font-bold">{ramToken}</span>
              <div className="flex items-center gap-1.5 shrink-0">
                <a
                  href={`/api/v3/ram-drop/${encodeURIComponent(ramToken)}`}
                  target="_blank"
                  rel="noopener noreferrer"
                  className="px-2 py-1 rounded border border-rose-500/40 text-[11px]"
                >
                  Open (Burns)
                </a>
                <button
                  onClick={() => handleCopy('ram', ramToken)}
                  className="px-2 py-1 rounded bg-rose-600 text-white text-[11px] flex items-center gap-1"
                >
                  {copiedId === 'ram' ? <Check size={11} /> : <Copy size={11} />} Copy Token
                </button>
              </div>
            </div>
          )}
        </div>

        {/* 4. Wi-Fi Direct / SoftAP Hotspot Boost */}
        <div className="p-5 rounded-xl border border-surface-200 dark:border-surface-800 bg-white dark:bg-surface-900 space-y-4">
          <h3 className="font-bold text-sm flex items-center gap-2">
            <Wifi size={16} className="text-amber-500" />
            Wi-Fi Direct / 5 GHz Hotspot Boost
          </h3>
          <p className="text-[11px] text-surface-500">
            Skip congested routers by hosting a direct 5 GHz hotspot on your laptop NIC with a scannable Wi-Fi QR code.
          </p>
          {hotspotResult ? (
            <div className="p-3 rounded-xl border border-emerald-500/30 bg-emerald-500/5 flex items-center gap-4">
              <img src={hotspotResult.qr_url} alt="Wi-Fi QR" className="w-24 h-24 rounded bg-white p-1" />
              <div className="text-xs font-mono space-y-1 min-w-0">
                <div>SSID: <strong>{hotspotResult.ssid}</strong></div>
                <div>Pass: <strong>{hotspotResult.password}</strong></div>
                {isAdmin && (
                  <button
                    onClick={async () => {
                      await api.hotspotDisable().catch(() => {});
                      setHotspotResult(null);
                      loadAll();
                    }}
                    className="mt-1 px-2.5 py-1 rounded bg-rose-600 text-white text-[11px]"
                  >
                    Stop Hotspot
                  </button>
                )}
              </div>
            </div>
          ) : (
            <div className="space-y-2 text-xs">
              <div className="font-mono text-[11px] text-surface-500">
                Interface: {hotspotInfo?.network?.wifi_iface || 'Ethernet / None'} • Link:{' '}
                {hotspotInfo?.network?.link_mbps ? `${hotspotInfo.network.link_mbps} Mbps` : 'N/A'} • Power Save:{' '}
                {hotspotInfo?.network?.power_save === true ? 'ON (slows Wi-Fi)' : hotspotInfo?.network?.power_save === false ? 'OFF' : 'N/A'}
              </div>
              {isAdmin ? (
                <button
                  onClick={handleStartHotspot}
                  className="px-3 py-1.5 rounded-lg bg-amber-600 hover:bg-amber-700 text-white font-semibold"
                >
                  Launch 5 GHz Direct Hotspot
                </button>
              ) : (
                <p className="text-[11px] text-surface-400">Admin login required to manage host Wi-Fi hotspot.</p>
              )}
            </div>
          )}
        </div>
      </div>

      {/* 5. Direct Drops Manager + Archive Explorer + Merkle + Swarm */}
      <div className="p-6 rounded-xl border border-surface-200 dark:border-surface-800 bg-white dark:bg-surface-900 space-y-4">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div>
            <h3 className="font-bold text-base flex items-center gap-2">
              <FolderArchive size={17} className="text-emerald-500" />
              Direct Drops, Archive Explorer &amp; 1-to-Many Swarms
            </h3>
            <p className="text-xs text-surface-500">
              Browse inside .zip/.tar archives without extracting, verify BLAKE2b/BLAKE3 Merkle roots, or start a LAN Swarm.
            </p>
          </div>
          {swarms.length > 0 && (
            <span className="px-2.5 py-1 rounded-full bg-emerald-500/15 text-emerald-600 dark:text-emerald-400 text-[11px] font-mono font-bold">
              {swarms.length} active swarm(s)
            </span>
          )}
        </div>

        {swarms.length > 0 && (
          <div className="p-3 rounded-xl border border-emerald-500/25 bg-emerald-500/5 space-y-2 text-xs">
            <div className="font-bold text-emerald-700 dark:text-emerald-300">Active LAN Swarms</div>
            <div className="flex flex-wrap gap-2">
              {swarms.map((sw) => (
                <button
                  key={sw.swarm_id}
                  onClick={() => handleSwarmDownload(sw)}
                  className="px-2.5 py-1.5 rounded-lg border border-emerald-500/40 bg-white dark:bg-surface-900 hover:bg-emerald-500/10 font-mono text-[11px] flex items-center gap-1.5"
                >
                  <Share2 size={11} className="text-emerald-500" />
                  <span>{sw.filename}</span>
                  <span className="text-surface-500">({sw.peer_count} peer{sw.peer_count === 1 ? '' : 's'})</span>
                  <span className="text-emerald-600 dark:text-emerald-400 font-bold">Swarm Get</span>
                </button>
              ))}
            </div>
          </div>
        )}

        {fastDlStatus && (
          <div className="p-3 rounded-lg border border-emerald-500/30 bg-emerald-500/10 text-xs font-mono space-y-1">
            <div className="flex justify-between">
              <span className="truncate font-bold">Downloading {fastDlStatus.filename} — {fastDlStatus.pct}%</span>
              <span>{formatBytes(fastDlStatus.speedBps)}/s</span>
            </div>
            <div className="w-full h-2 rounded-full bg-surface-200 dark:bg-surface-800 overflow-hidden">
              <div className="h-full bg-emerald-500 transition-all" style={{ width: `${fastDlStatus.pct}%` }} />
            </div>
          </div>
        )}

        {merkleResult && (
          <div className="p-3 rounded-lg bg-blue-500/10 border border-blue-500/20 text-xs font-mono flex items-center justify-between gap-2">
            <span className="truncate">
              <ShieldCheck size={13} className="inline mr-1 text-blue-500" />
              {merkleResult.filename} ({merkleResult.algo}): <strong>{merkleResult.merkle_root}</strong>
            </span>
            <button onClick={() => setMerkleResult(null)} className="text-surface-400 hover:text-surface-900">
              <X size={13} />
            </button>
          </div>
        )}

        {resumable.length > 0 && (
          <div className="p-3 rounded-xl border border-amber-500/30 bg-amber-500/5 text-xs space-y-1.5">
            <div className="font-bold text-amber-700 dark:text-amber-300">
              Interrupted Resumable Transfers ({resumable.length}) — Re-drop same file in Send Files to resume instantly!
            </div>
            {resumable.map((r) => (
              <div key={r.transfer_id} className="font-mono text-[11px] flex justify-between">
                <span>{r.filename}</span>
                <span>{r.completed_count}/{r.chunk_count} chunks ({formatBytes(r.size)})</span>
              </div>
            ))}
          </div>
        )}

        {drops.length === 0 ? (
          <div className="py-8 text-center text-xs text-surface-400 border border-dashed border-surface-200 dark:border-surface-800 rounded-xl">
            No files in direct_drops yet. Send a file using <strong>Turbo to Host PC</strong> or <code>./sd send</code>.
          </div>
        ) : (
          <div className="border border-surface-200 dark:border-surface-800 rounded-xl overflow-x-auto">
            <table className="w-full text-xs text-left">
              <thead className="bg-surface-100 dark:bg-surface-800 font-mono text-surface-600 dark:text-surface-400">
                <tr>
                  <th className="p-3">Filename</th>
                  <th className="p-3">Size</th>
                  <th className="p-3 text-right">Actions</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-surface-200 dark:divide-surface-800 font-mono">
                {drops.map((d) => (
                  <tr key={d.filename} className="hover:bg-surface-50 dark:hover:bg-surface-800/40">
                    <td className="p-3 font-bold truncate max-w-[260px]">{d.filename}</td>
                    <td className="p-3">{formatBytes(d.size)}</td>
                    <td className="p-3 text-right space-x-1.5 whitespace-nowrap">
                      {d.is_archive && (
                        <button
                          onClick={() => handleOpenArchive(d.filename)}
                          className="px-2 py-1 rounded border border-blue-500/30 text-blue-600 dark:text-blue-400 hover:bg-blue-500/10"
                        >
                          Browse Zip
                        </button>
                      )}
                      <button
                        onClick={async () => {
                          const res = await api.turboV3Merkle(d.filename);
                          setMerkleResult({ filename: res.filename, algo: res.algo, merkle_root: res.merkle_root });
                        }}
                        className="px-2 py-1 rounded border border-surface-300 dark:border-surface-700 hover:bg-surface-100 dark:hover:bg-surface-800 inline-flex items-center gap-1"
                        title="Compute Merkle Tree Root"
                      >
                        <Hash size={11} /> Merkle
                      </button>
                      <button
                        onClick={async () => {
                          const sw = await api.swarmCreate(d.filename);
                          alert(`Swarm created: ${sw.swarm_id} (${sw.chunk_count} chunks)`);
                          loadAll();
                        }}
                        className="px-2 py-1 rounded border border-emerald-500/30 text-emerald-600 dark:text-emerald-400 hover:bg-emerald-500/10 inline-flex items-center gap-1"
                        title="Launch 1-to-Many LAN Swarm"
                      >
                        <Share2 size={11} /> Swarm
                      </button>
                      <button
                        onClick={() => handlePreviewFile(d.filename)}
                        className="px-2 py-1 rounded border border-violet-500/30 text-violet-600 dark:text-violet-400 hover:bg-violet-500/10 inline-flex items-center gap-1"
                        title="Preview code, text, JSON, logs, images, audio, video, or PDF inline"
                      >
                        <Eye size={11} /> Preview
                      </button>
                      <button
                        onClick={() => handleFastDownload(d)}
                        className="px-2 py-1 rounded bg-amber-600 text-white hover:bg-amber-700 inline-flex items-center gap-1"
                        title="6x concurrent byte-range download (direct to disk in Chromium)"
                      >
                        <Zap size={11} /> 6x Get
                      </button>
                      <a
                        href={`/api/v3/turbo/download/${encodeURIComponent(d.filename)}`}
                        className="px-2 py-1 rounded bg-emerald-600 text-white hover:bg-emerald-700 inline-flex items-center gap-1"
                      >
                        <Download size={11} /> Get
                      </a>
                      {isAdmin && (
                        <button
                          onClick={async () => {
                            if (confirm(`Delete ${d.filename}?`)) {
                              await api.turboV3DeleteFile(d.filename);
                              loadAll();
                            }
                          }}
                          className="px-2 py-1 rounded text-rose-500 hover:bg-rose-500/10"
                        >
                          <Trash2 size={11} className="inline" />
                        </button>
                      )}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </div>

      {/* 6. Live Sync Folders & CLI Snippet */}
      <div className="p-6 rounded-xl border border-surface-200 dark:border-surface-800 bg-white dark:bg-surface-900 space-y-4">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div>
            <h3 className="font-bold text-base flex items-center gap-2">
              <FolderSync size={17} className="text-blue-500" />
              Delta-Sync Folders &amp; Power CLI
            </h3>
            <p className="text-xs text-surface-500">
              Only changed files sync over the LAN. Use <code>./sd sync &lt;local_dir&gt; &lt;folder_id&gt;</code> on any host.
            </p>
          </div>
          <form onSubmit={handleCreateSyncFolder} className="flex gap-2">
            <input
              type="text"
              placeholder="New folder name..."
              value={newSyncName}
              onChange={(e) => setNewSyncName(e.target.value)}
              className="px-3 py-1.5 text-xs rounded-lg border border-surface-300 dark:border-surface-700 bg-surface-50 dark:bg-surface-950"
            />
            <button
              type="submit"
              disabled={!newSyncName.trim()}
              className="px-3 py-1.5 rounded-lg bg-blue-600 hover:bg-blue-700 disabled:opacity-40 text-white text-xs font-semibold flex items-center gap-1"
            >
              <Plus size={13} /> Create
            </button>
          </form>
        </div>

        {syncFolders.length > 0 && (
          <div className="grid grid-cols-1 md:grid-cols-2 gap-3 text-xs font-mono">
            {syncFolders.map((f) => (
              <div key={f.id} className="p-3 rounded-lg border border-surface-200 dark:border-surface-800 bg-surface-50 dark:bg-surface-950 flex items-center justify-between gap-2">
                <div className="min-w-0">
                  <div className="font-bold font-sans text-sm truncate">{f.name}</div>
                  <div className="text-[11px] text-surface-500">
                    {f.id} • {f.file_count} files ({formatBytes(f.total_size)})
                  </div>
                </div>
                <button
                  onClick={() => handleCopy(f.id, `./sd sync ./my_folder ${f.id}`)}
                  className="px-2 py-1 rounded border border-surface-300 dark:border-surface-700 text-[10px] shrink-0"
                >
                  {copiedId === f.id ? 'Copied!' : 'Copy CLI'}
                </button>
              </div>
            ))}
          </div>
        )}
      </div>

      {/* Rich File Preview Modal */}
      {previewData && (
        <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/70 backdrop-blur-sm">
          <div className="bg-white dark:bg-surface-900 border border-surface-200 dark:border-surface-800 rounded-2xl max-w-4xl w-full max-h-[85vh] flex flex-col shadow-2xl overflow-hidden">
            <div className="p-4 border-b border-surface-200 dark:border-surface-800 flex items-center justify-between gap-2">
              <div className="min-w-0">
                <h3 className="font-bold text-sm truncate">Preview: {previewData.filename}</h3>
                <span className="text-[11px] font-mono text-surface-500">
                  {formatBytes(previewData.size)} {previewData.mime ? `• ${previewData.mime}` : ''} {previewData.truncated ? '• First 256 KB' : ''}
                </span>
              </div>
              <div className="flex items-center gap-2 shrink-0">
                <a
                  href={`/api/v3/turbo/download/${encodeURIComponent(previewData.filename)}`}
                  className="px-2.5 py-1 rounded-lg bg-emerald-600 text-white text-xs font-semibold inline-flex items-center gap-1"
                >
                  <Download size={12} /> Download
                </a>
                <button onClick={() => setPreviewData(null)} className="p-1 text-surface-400 hover:text-surface-900">
                  <X size={18} />
                </button>
              </div>
            </div>
            <div className="flex-1 overflow-auto p-4 bg-surface-50 dark:bg-surface-950">
              {previewData.kind === 'text' && (
                <pre className="text-xs font-mono whitespace-pre-wrap break-words text-surface-800 dark:text-surface-200">
                  {previewData.content}
                </pre>
              )}
              {previewData.kind === 'media' && previewData.mime?.startsWith('image/') && (
                <img
                  src={`/api/v3/turbo/download/${encodeURIComponent(previewData.filename)}`}
                  alt={previewData.filename}
                  className="max-h-[65vh] mx-auto rounded-lg"
                />
              )}
              {previewData.kind === 'media' && previewData.mime?.startsWith('video/') && (
                <video
                  src={`/api/v3/turbo/download/${encodeURIComponent(previewData.filename)}`}
                  controls
                  className="max-h-[65vh] w-full rounded-lg bg-black"
                />
              )}
              {previewData.kind === 'media' && previewData.mime?.startsWith('audio/') && (
                <audio
                  src={`/api/v3/turbo/download/${encodeURIComponent(previewData.filename)}`}
                  controls
                  className="w-full"
                />
              )}
              {previewData.kind === 'media' && previewData.mime === 'application/pdf' && (
                <iframe
                  src={`/api/v3/turbo/download/${encodeURIComponent(previewData.filename)}`}
                  className="w-full h-[65vh] rounded-lg border border-surface-300 dark:border-surface-700"
                  title={previewData.filename}
                />
              )}
              {previewData.kind === 'binary' && (
                <div className="py-12 text-center text-xs text-surface-500 space-y-2">
                  <p>Binary file ({previewData.mime || 'octet-stream'}) — inline preview unavailable.</p>
                </div>
              )}
            </div>
          </div>
        </div>
      )}

      {/* Archive Explorer Modal */}
      {archiveTarget && (
        <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/60 backdrop-blur-sm">
          <div className="bg-white dark:bg-surface-900 border border-surface-200 dark:border-surface-800 rounded-2xl max-w-2xl w-full max-h-[80vh] flex flex-col shadow-2xl overflow-hidden">
            <div className="p-4 border-b border-surface-200 dark:border-surface-800 flex items-center justify-between">
              <div>
                <h3 className="font-bold text-sm">Archive Explorer: {archiveTarget}</h3>
                <span className="text-[11px] font-mono text-surface-500">{archiveEntries.length} entries</span>
              </div>
              <button onClick={() => setArchiveTarget(null)} className="p-1 text-surface-400 hover:text-surface-900">
                <X size={18} />
              </button>
            </div>
            <div className="flex-1 overflow-y-auto p-4 space-y-1 font-mono text-xs">
              {archiveEntries.map((e, idx) => (
                <div key={idx} className="flex items-center justify-between p-2 rounded hover:bg-surface-100 dark:hover:bg-surface-800/60 gap-2">
                  <span className="truncate">{e.is_dir ? `📁 ${e.name}` : e.name}</span>
                  <div className="flex items-center gap-2 shrink-0">
                    <span className="text-surface-500">{e.is_dir ? 'DIR' : formatBytes(e.size)}</span>
                    {!e.is_dir && (
                      <a
                        href={`/api/v3/archive/extract?filename=${encodeURIComponent(archiveTarget)}&member=${encodeURIComponent(e.name)}`}
                        className="px-2 py-0.5 rounded bg-emerald-600 text-white text-[10px]"
                      >
                        Extract
                      </a>
                    )}
                  </div>
                </div>
              ))}
            </div>
          </div>
        </div>
      )}
    </div>
  );
};
