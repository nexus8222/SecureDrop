import React, { useState, useEffect, useCallback } from 'react';
import {
  Download,
  AlertCircle,
  FileArchive,
  Copy,
  Check,
  Clipboard,
  Lock,
  Key,
  File as FileIcon,
  ShieldCheck,
} from 'lucide-react';
import { api, copyTextToClipboard, formatBytes, getLocalShareKey } from '../api';
import { FileItem, ShareItem } from '../types';
import { cryptoPool, hasSubtleCrypto, importAesKey } from '../crypto';

interface ReceiveTerminalProps {
  initialToken?: string;
}

export const ReceiveTerminal: React.FC<ReceiveTerminalProps> = ({ initialToken }) => {
  const [pin, setPin] = useState('');
  const [tokenInput, setTokenInput] = useState(initialToken || '');
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [shareData, setShareData] = useState<ShareItem | null>(null);
  const [manifest, setManifest] = useState<any | null>(null);
  const [ticket, setTicket] = useState<string | undefined>(undefined);
  const [unlockPassword, setUnlockPassword] = useState('');
  const [copiedClip, setCopiedClip] = useState(false);

  // Client-side E2EE decryption progress
  const [downloadingFileId, setDownloadingFileId] = useState<string | null>(null);
  const [downloadPercent, setDownloadPercent] = useState(0);
  const [downloadSpeed, setDownloadSpeed] = useState('');

  const getFragmentKey = () => {
    const hash = window.location.hash || '';
    const match = hash.match(/key=([^&]+)/);
    return match ? decodeURIComponent(match[1]) : undefined;
  };
  const [decryptKey, setDecryptKey] = useState<string>(getFragmentKey() || '');

  const loadByToken = useCallback(async (tok: string, activeTicket?: string) => {
    if (!tok.trim()) return;
    setLoading(true);
    setError(null);
    try {
      const share = await api.getShareMeta(tok.trim(), activeTicket);
      setShareData(share);
      const localKey = getLocalShareKey(share.token);
      if (localKey && !getFragmentKey()) {
        setDecryptKey((prev) => prev || localKey);
      }
      if (!share.locked) {
        try {
          const man = await api.getManifest(share.token, activeTicket);
          if (man && man.manifest) setManifest(man.manifest);
        } catch {}
      }
    } catch (err: any) {
      setError(err.message || 'Share not found');
      setShareData(null);
      setManifest(null);
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    if (initialToken) {
      setTokenInput(initialToken);
      const frag = getFragmentKey();
      if (frag) setDecryptKey(frag);
      loadByToken(initialToken);
    }
  }, [initialToken, loadByToken]);

  const handleKeypadPress = useCallback((digit: string) => {
    setPin((prev) => (prev.length < 4 ? prev + digit : prev));
  }, []);

  const handleBackspace = useCallback(() => {
    setPin((prev) => prev.slice(0, -1));
  }, []);

  const handleClear = useCallback(() => {
    setPin('');
  }, []);

  // Keyboard support for 4-digit PIN entry (when not typing in an input)
  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      const tag = (document.activeElement?.tagName || '').toLowerCase();
      if (tag === 'input' || tag === 'textarea' || tag === 'select') return;
      if (/^[0-9]$/.test(e.key)) {
        handleKeypadPress(e.key);
      } else if (e.key === 'Backspace') {
        handleBackspace();
      } else if (e.key === 'Escape') {
        handleClear();
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [handleKeypadPress, handleBackspace, handleClear]);

  const fetchShareByPin = useCallback(async (lookupPin: string) => {
    setLoading(true);
    setError(null);
    setTicket(undefined);
    try {
      const share: any = await api.getShareByPin(lookupPin);
      const localKey = getLocalShareKey(share.token);
      if (localKey) setDecryptKey((prev) => prev || localKey);

      if (share.requires_password || share.requires_approval) {
        setShareData({ ...share, locked: true });
      } else {
        const fullMeta = await api.getShareMeta(share.token);
        setShareData(fullMeta);
        try {
          const man = await api.getManifest(share.token);
          if (man && man.manifest) setManifest(man.manifest);
        } catch {}
      }
    } catch (err: any) {
      setError(err.message || 'Share not found with this PIN');
      setShareData(null);
      setManifest(null);
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    if (pin.length === 4) {
      fetchShareByPin(pin);
    }
  }, [pin, fetchShareByPin]);

  const handleTokenLookup = async () => {
    const raw = tokenInput.trim();
    if (!raw) return;
    setTicket(undefined);
    setError(null);

    // 1. RAM-Only Burn-After-Read Drop (`ram_...`)
    if (raw.startsWith('ram_')) {
      setLoading(true);
      try {
        const res = await api.ramDropRead(raw);
        setShareData({
          token: raw,
          pin: '',
          title: res.burned ? 'RAM Drop (Burned After Read!)' : 'RAM Ephemeral Drop',
          mode: 'clipboard',
          status: 'open',
          created_at: Math.floor(Date.now() / 1000),
          downloads: 1,
          clipboard: {
            id: raw,
            text: res.text,
            char_count: res.text.length,
            line_count: res.text.split('\n').length,
            created_at: Math.floor(Date.now() / 1000),
          },
        });
      } catch (err: any) {
        setError(err.message || 'RAM drop expired or already burned');
        setShareData(null);
      } finally {
        setLoading(false);
      }
      return;
    }

    // 2. PAKE Wormhole Word-Phrase Code (`42-cobalt-otter`)
    if (/^\d{2}-[a-z]+-[a-z]+$/i.test(raw)) {
      setLoading(true);
      try {
        const wh = await api.wormholeGet(raw);
        if (wh.metadata?.token) {
          if (wh.metadata.key) setDecryptKey(wh.metadata.key);
          await loadByToken(wh.metadata.token);
          return;
        }
        setError(`Wormhole "${raw}" is active (claimed: ${wh.claimed ? 'yes' : 'no'}).`);
      } catch (err: any) {
        setError(err.message || 'Wormhole code not found or expired');
      } finally {
        setLoading(false);
      }
      return;
    }

    await loadByToken(raw);
  };

  const handleUnlockShare = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!shareData) return;
    setError(null);
    try {
      const res = await api.unlockShare(shareData.token, {
        password: unlockPassword || undefined,
      });
      if (res.pending_approval) {
        setError('Waiting for host/admin approval...');
        setTicket(res.ticket);
        return;
      }
      if (res.ticket) {
        setTicket(res.ticket);
        setUnlockPassword('');
        await loadByToken(shareData.token, res.ticket);
      }
    } catch (err: any) {
      setError(err.message || 'Incorrect password');
    }
  };

  // True Zero-Knowledge Client-Side Parallel Chunk Decryption
  // Streams straight to disk via File System Access API (constant ~16MB RAM even for 10GB+ files!)
  const handleZeroKnowledgeDownload = async (file: FileItem) => {
    if (!shareData) return;
    const keyStr = decryptKey.trim();
    if (!keyStr) {
      setError('This share is Zero-Knowledge E2EE. Enter the decryption key or open the full #key=... link.');
      return;
    }

    setError(null);
    setDownloadingFileId(file.id);
    setDownloadPercent(0);
    setDownloadSpeed('');

    try {
      const startTime = performance.now();
      const totalChunks = file.chunk_count;
      let completedBytes = 0;

      if (hasSubtleCrypto) {
        const cryptoKey = await importAesKey(keyStr);

        // Prefer direct-to-disk streaming for zero RAM pressure on 10GB+ files
        let writable: any = null;
        if (typeof (window as any).showSaveFilePicker === 'function') {
          try {
            const handle = await (window as any).showSaveFilePicker({ suggestedName: file.name });
            writable = await handle.createWritable();
          } catch (err: any) {
            if (err?.name === 'AbortError') {
              setDownloadingFileId(null);
              return;
            }
          }
        }

        const fetchAndDecrypt = async (idx: number): Promise<ArrayBuffer> => {
          const url = `/api/shares/${shareData.token}/files/${file.id}/chunks/${idx}${ticket ? `?ticket=${encodeURIComponent(ticket)}` : ''}`;
          const res = await fetch(url, { credentials: 'include' });
          if (!res.ok) throw new Error(`Chunk ${idx} fetch failed (HTTP ${res.status})`);
          const cipherBuf = await res.arrayBuffer();
          return cryptoPool.decrypt(keyStr, cryptoKey, cipherBuf);
        };

        if (writable) {
          // Sliding 4-chunk parallel prefetch window -> writes sequentially to disk with ~16MB RAM!
          const WINDOW = 4;
          const inFlight = new Map<number, Promise<ArrayBuffer>>();
          for (let i = 0; i < Math.min(WINDOW, totalChunks); i++) {
            inFlight.set(i, fetchAndDecrypt(i));
          }
          try {
            for (let idx = 0; idx < totalChunks; idx++) {
              const plainBuf = await inFlight.get(idx)!;
              inFlight.delete(idx);
              if (idx + WINDOW < totalChunks) {
                inFlight.set(idx + WINDOW, fetchAndDecrypt(idx + WINDOW));
              }
              await writable.write(plainBuf);
              completedBytes += plainBuf.byteLength;
              const elapsed = Math.max((performance.now() - startTime) / 1000, 0.001);
              setDownloadPercent(file.size > 0 ? Math.min(100, Math.round((completedBytes / file.size) * 100)) : 100);
              setDownloadSpeed(`${formatBytes(completedBytes / elapsed)}/s`);
            }
            await writable.close();
          } catch (e) {
            await writable.abort?.().catch(() => {});
            throw e;
          }
        } else {
          // Fallback for browsers without File System Access API
          const decryptedParts: ArrayBuffer[] = new Array(totalChunks);
          let cursor = 0;
          const workers = Math.min(4, Math.max(1, totalChunks));
          await Promise.all(
            Array.from({ length: workers }, async () => {
              while (true) {
                const idx = cursor++;
                if (idx >= totalChunks) break;
                const plainBuf = await fetchAndDecrypt(idx);
                decryptedParts[idx] = plainBuf;
                completedBytes += plainBuf.byteLength;
                const elapsed = Math.max((performance.now() - startTime) / 1000, 0.001);
                setDownloadPercent(file.size > 0 ? Math.min(100, Math.round((completedBytes / file.size) * 100)) : 100);
                setDownloadSpeed(`${formatBytes(completedBytes / elapsed)}/s`);
              }
            })
          );
          const blob = new Blob(decryptedParts, { type: file.mime || 'application/octet-stream' });
          const blobUrl = URL.createObjectURL(blob);
          const a = document.createElement('a');
          a.href = blobUrl;
          a.download = file.name;
          document.body.appendChild(a);
          a.click();
          document.body.removeChild(a);
          setTimeout(() => URL.revokeObjectURL(blobUrl), 10000);
        }
        await api.downloadComplete(shareData.token, ticket).catch(() => {});
      } else {
        // Non-HTTPS fallback: pass key via header (NOT query string) so it stays out of URLs/history
        const url = `/api/shares/${shareData.token}/files/${file.id}/stream?download=true${ticket ? `&ticket=${encodeURIComponent(ticket)}` : ''}`;
        const res = await fetch(url, {
          credentials: 'include',
          headers: { 'x-decrypt-key': keyStr },
        });
        if (!res.ok) throw new Error(`Download failed (HTTP ${res.status})`);
        const blob = await res.blob();
        const blobUrl = URL.createObjectURL(blob);
        const a = document.createElement('a');
        a.href = blobUrl;
        a.download = file.name;
        document.body.appendChild(a);
        a.click();
        document.body.removeChild(a);
        setTimeout(() => URL.revokeObjectURL(blobUrl), 10000);
      }
    } catch (err: any) {
      setError(`Decryption/download failed: ${err.message || 'Check E2EE key'}`);
    } finally {
      setDownloadingFileId(null);
    }
  };

  const buildTicketQuery = (extra?: Record<string, string>) => {
    const params = new URLSearchParams();
    if (ticket) params.set('ticket', ticket);
    if (extra) {
      for (const [k, v] of Object.entries(extra)) params.set(k, v);
    }
    const qs = params.toString();
    return qs ? `?${qs}` : '';
  };

  const isClientE2EE = shareData?.encryption_mode === 'browser-aes-gcm';

  return (
    <div className="max-w-4xl mx-auto space-y-6">
      <div className="p-6 rounded-xl border border-surface-200 dark:border-surface-800 bg-white dark:bg-surface-900 space-y-6">
        <div>
          <h2 className="font-bold text-lg">Receive LAN Payload</h2>
          <p className="text-xs text-surface-500">
            Type or tap a 4-digit PIN code, paste a share token, or open a `#key=...` Zero-Knowledge link.
          </p>
        </div>

        <div className="grid grid-cols-1 md:grid-cols-2 gap-8 items-start">
          {/* Keypad */}
          <div className="flex flex-col items-center gap-4">
            <div className="w-full max-w-xs flex flex-col items-center gap-3">
              <span className="text-xs uppercase font-mono tracking-widest text-surface-500">
                Enter 4-Digit PIN (Keyboard Ready)
              </span>

              <div className="flex gap-3">
                {[0, 1, 2, 3].map((idx) => (
                  <div
                    key={idx}
                    className={`w-14 h-16 rounded-xl border-2 flex items-center justify-center text-2xl font-bold font-mono transition-all ${
                      pin[idx]
                        ? 'border-emerald-500 bg-emerald-500/10 text-emerald-600 dark:text-emerald-400'
                        : 'border-surface-200 dark:border-surface-800 bg-surface-50 dark:bg-surface-950 text-surface-400'
                    }`}
                  >
                    {pin[idx] || '·'}
                  </div>
                ))}
              </div>

              <div className="grid grid-cols-3 gap-2 w-full mt-2">
                {['1', '2', '3', '4', '5', '6', '7', '8', '9', 'C', '0', '⌫'].map((k) => (
                  <button
                    key={k}
                    onClick={() => {
                      if (k === 'C') handleClear();
                      else if (k === '⌫') handleBackspace();
                      else handleKeypadPress(k);
                    }}
                    className="h-12 rounded-xl border border-surface-200 dark:border-surface-800 bg-surface-50 dark:bg-surface-950 hover:bg-surface-100 dark:hover:bg-surface-800 font-bold text-lg transition-colors flex items-center justify-center"
                  >
                    {k}
                  </button>
                ))}
              </div>
            </div>
          </div>

          {/* Token Lookup & Resolved Share */}
          <div className="space-y-4">
            <div className="p-4 rounded-xl border border-surface-200 dark:border-surface-800 bg-surface-50 dark:bg-surface-950 space-y-3">
              <span className="text-xs font-semibold text-surface-700 dark:text-surface-300">
                Or Lookup by Token, RAM Drop, or Wormhole Code
              </span>
              <div className="flex gap-2">
                <input
                  type="text"
                  placeholder="token, ram_xxx, or 42-cobalt-otter"
                  value={tokenInput}
                  onChange={(e) => setTokenInput(e.target.value)}
                  onKeyDown={(e) => {
                    if (e.key === 'Enter') handleTokenLookup();
                  }}
                  className="flex-1 px-3 py-1.5 text-xs rounded-lg border border-surface-300 dark:border-surface-700 bg-white dark:bg-surface-900 font-mono focus:outline-none focus:border-emerald-500"
                />
                <button
                  onClick={handleTokenLookup}
                  className="px-4 py-1.5 rounded-lg bg-surface-900 text-white dark:bg-surface-100 dark:text-surface-900 text-xs font-medium hover:opacity-90"
                >
                  Inspect
                </button>
              </div>
            </div>

            {loading && (
              <div className="p-4 rounded-xl border border-surface-200 dark:border-surface-800 text-center text-xs text-surface-500 font-mono animate-pulse">
                Resolving payload from local storage node...
              </div>
            )}

            {error && (
              <div className="p-4 rounded-xl border border-rose-500/20 bg-rose-500/10 text-rose-600 dark:text-rose-400 text-xs flex items-center gap-2">
                <AlertCircle size={16} className="shrink-0" />
                <span>{error}</span>
              </div>
            )}

            {shareData && (
              <div className="p-5 rounded-xl border border-emerald-500/30 bg-emerald-500/5 dark:bg-emerald-950/20 space-y-4">
                <div className="flex items-center justify-between gap-2">
                  <div className="flex items-center gap-2 min-w-0">
                    {shareData.mode === 'clipboard' ? (
                      <Clipboard size={20} className="text-emerald-500 shrink-0" />
                    ) : (
                      <FileArchive size={20} className="text-emerald-500 shrink-0" />
                    )}
                    <div className="min-w-0">
                      <h3 className="font-bold text-sm text-emerald-950 dark:text-emerald-100 truncate">
                        {shareData.title}
                      </h3>
                      <p className="text-[11px] text-surface-500 font-mono">
                        Token: {shareData.token} {shareData.pin ? `• PIN: ${shareData.pin}` : ''}
                      </p>
                    </div>
                  </div>
                  <span className="px-2 py-0.5 rounded text-[10px] uppercase font-bold bg-emerald-500/20 text-emerald-600 dark:text-emerald-400 border border-emerald-500/30 shrink-0">
                    {shareData.locked ? 'Locked' : isClientE2EE ? 'E2EE' : 'Active'}
                  </span>
                </div>

                {/* Zero-Knowledge E2EE Key Input if browser-encrypted */}
                {!shareData.locked && isClientE2EE && (
                  <div className="p-3 rounded-lg border border-emerald-500/20 bg-white/80 dark:bg-surface-900/80 space-y-1.5">
                    <div className="flex items-center justify-between text-[11px]">
                      <span className="font-semibold text-emerald-700 dark:text-emerald-300 flex items-center gap-1">
                        <ShieldCheck size={13} /> Zero-Knowledge Client Decryption
                      </span>
                      <span className="font-mono text-surface-400">AES-GCM 256</span>
                    </div>
                    <div className="flex items-center gap-2">
                      <Key size={13} className="text-surface-400 shrink-0" />
                      <input
                        type="password"
                        placeholder="Paste E2EE key (auto-filled from #key= link)"
                        value={decryptKey}
                        onChange={(e) => setDecryptKey(e.target.value)}
                        className="flex-1 px-2.5 py-1 text-xs rounded border border-surface-300 dark:border-surface-700 bg-surface-50 dark:bg-surface-950 font-mono"
                      />
                    </div>
                  </div>
                )}

                {shareData.locked ? (
                  <form onSubmit={handleUnlockShare} className="space-y-3 pt-2 border-t border-emerald-500/20">
                    <div className="flex items-center gap-2 text-xs text-amber-600 dark:text-amber-400 font-medium">
                      <Lock size={14} />
                      <span>This payload requires password or admin approval to unlock.</span>
                    </div>
                    {shareData.requires_password && (
                      <input
                        type="password"
                        placeholder="Enter access password..."
                        value={unlockPassword}
                        onChange={(e) => setUnlockPassword(e.target.value)}
                        className="w-full px-3 py-1.5 text-xs rounded-lg border border-surface-300 dark:border-surface-700 bg-white dark:bg-surface-900 focus:outline-none focus:border-emerald-500"
                      />
                    )}
                    <button
                      type="submit"
                      className="w-full py-2 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white font-semibold text-xs"
                    >
                      {shareData.requires_approval ? 'Request Access Approval' : 'Unlock Payload'}
                    </button>
                  </form>
                ) : shareData.mode === 'clipboard' && shareData.clipboard ? (
                  <div className="space-y-3 pt-2 border-t border-emerald-500/20">
                    <span className="font-medium text-xs text-surface-700 dark:text-surface-300 flex items-center gap-1.5">
                      <Clipboard size={13} className="text-emerald-500" />
                      Shared Clipboard Snippet ({shareData.clipboard.char_count} chars)
                    </span>
                    <pre className="p-3 rounded-lg bg-white/80 dark:bg-surface-900/80 border border-emerald-500/20 text-xs font-mono max-h-60 overflow-y-auto whitespace-pre-wrap select-all break-words">
                      {shareData.clipboard.text}
                    </pre>
                    <button
                      onClick={async () => {
                        if (await copyTextToClipboard(shareData.clipboard!.text)) {
                          setCopiedClip(true);
                          setTimeout(() => setCopiedClip(false), 1600);
                        }
                      }}
                      className="w-full py-2 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white font-semibold text-xs flex items-center justify-center gap-2"
                    >
                      {copiedClip ? <Check size={14} /> : <Copy size={14} />}
                      {copiedClip ? 'Copied to Clipboard' : 'Copy Clipboard Text'}
                    </button>
                  </div>
                ) : (
                  <div className="space-y-3 pt-2 border-t border-emerald-500/20">
                    {downloadingFileId && (
                      <div className="p-2.5 rounded-lg bg-white/80 dark:bg-surface-900/80 border border-emerald-500/30 space-y-1.5 text-xs font-mono">
                        <div className="flex justify-between text-emerald-600 dark:text-emerald-400">
                          <span>Decrypting in browser... {downloadPercent}%</span>
                          <span>{downloadSpeed}</span>
                        </div>
                        <div className="w-full h-1.5 rounded-full bg-surface-200 dark:bg-surface-800 overflow-hidden">
                          <div className="h-full bg-emerald-500 transition-all" style={{ width: `${downloadPercent}%` }} />
                        </div>
                      </div>
                    )}

                    {(shareData.files?.length || manifest?.files?.length) ? (
                      <div className="space-y-2">
                        <div className="text-xs font-medium text-surface-700 dark:text-surface-300">
                          Files ({shareData.files?.length || manifest?.total_files || 0}
                          {manifest?.total_size ? `, ${formatBytes(manifest.total_size)}` : ''})
                        </div>
                        <div className="max-h-48 overflow-y-auto space-y-1.5">
                          {(shareData.files || []).map((f) => (
                            <div
                              key={f.id}
                              className="flex items-center justify-between p-2 rounded-lg bg-white/70 dark:bg-surface-900/70 border border-surface-200 dark:border-surface-800 text-xs font-mono gap-2"
                            >
                              <div className="flex items-center gap-2 min-w-0">
                                <FileIcon size={13} className="text-surface-400 shrink-0" />
                                <span className="truncate">{f.name}</span>
                              </div>
                              <div className="flex items-center gap-2 shrink-0">
                                <span className="text-[11px] text-surface-500">{formatBytes(f.size)}</span>
                                {isClientE2EE ? (
                                  <button
                                    disabled={downloadingFileId === f.id}
                                    onClick={() => handleZeroKnowledgeDownload(f)}
                                    className="px-2.5 py-1 rounded bg-emerald-600 hover:bg-emerald-700 disabled:opacity-50 text-white text-[11px] font-semibold flex items-center gap-1"
                                  >
                                    <Download size={11} /> Decrypt & Save
                                  </button>
                                ) : (
                                  <a
                                    href={`/api/shares/${shareData.token}/files/${f.id}/stream${buildTicketQuery({ download: 'true' })}`}
                                    className="px-2.5 py-1 rounded bg-emerald-600 hover:bg-emerald-700 text-white text-[11px] font-semibold flex items-center gap-1"
                                  >
                                    <Download size={11} /> Get
                                  </a>
                                )}
                              </div>
                            </div>
                          ))}
                        </div>
                      </div>
                    ) : null}

                    {!isClientE2EE && (
                      <a
                        href={`/api/shares/${shareData.token}/zip${buildTicketQuery()}`}
                        className="w-full py-2 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white font-semibold text-xs flex items-center justify-center gap-2 shadow-sm transition-colors"
                      >
                        <Download size={14} /> Download ZIP Archive
                      </a>
                    )}
                  </div>
                )}
              </div>
            )}
          </div>
        </div>
      </div>
    </div>
  );
};
