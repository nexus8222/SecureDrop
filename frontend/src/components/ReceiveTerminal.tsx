import React, { useState, useEffect, useCallback } from 'react';
import {
  Download,
  AlertCircle,
  FileArchive,
  Copy,
  Check,
  Clipboard,
  Lock,
  File as FileIcon,
} from 'lucide-react';
import { api, copyTextToClipboard } from '../api';
import { ShareItem } from '../types';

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

  // Extract optional #key=... fragment from URL
  const getFragmentKey = () => {
    const hash = window.location.hash || '';
    const match = hash.match(/key=([^&]+)/);
    return match ? decodeURIComponent(match[1]) : undefined;
  };
  const [decryptKey, setDecryptKey] = useState<string | undefined>(getFragmentKey);

  const loadByToken = useCallback(async (tok: string, activeTicket?: string) => {
    if (!tok.trim()) return;
    setLoading(true);
    setError(null);
    try {
      const share = await api.getShareMeta(tok.trim(), activeTicket);
      setShareData(share);
      try {
        const man = await api.getManifest(share.token);
        if (man && man.manifest) setManifest(man.manifest);
      } catch {}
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
      setDecryptKey(getFragmentKey());
      loadByToken(initialToken);
    }
  }, [initialToken, loadByToken]);

  // Keypad inputs
  const handleKeypadPress = (digit: string) => {
    if (pin.length < 4) {
      setPin((prev) => prev + digit);
    }
  };

  const handleBackspace = () => {
    setPin((prev) => prev.slice(0, -1));
  };

  const handleClear = () => {
    setPin('');
  };

  // Auto-fetch share once 4 digits entered
  useEffect(() => {
    if (pin.length === 4) {
      fetchShareByPin(pin);
    }
  }, [pin]);

  const fetchShareByPin = async (lookupPin: string) => {
    setLoading(true);
    setError(null);
    setTicket(undefined);
    try {
      const share: any = await api.getShareByPin(lookupPin);
      if (share.key && share.key !== 'server') {
        setDecryptKey(share.key);
      }
      // If share requires password or approval, mark locked
      if (share.requires_password || share.requires_approval) {
        setShareData({ ...share, locked: true });
      } else {
        // Fetch full metadata including files/clipboard
        const fullMeta = await api.getShareMeta(share.token);
        setShareData(fullMeta);
      }

      try {
        const man = await api.getManifest(share.token);
        if (man && man.manifest) setManifest(man.manifest);
      } catch {}
    } catch (err: any) {
      setError(err.message || 'Share not found with this PIN');
      setShareData(null);
      setManifest(null);
    } finally {
      setLoading(false);
    }
  };

  const handleTokenLookup = async () => {
    if (!tokenInput.trim()) return;
    setTicket(undefined);
    await loadByToken(tokenInput.trim());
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

  const buildQueryParams = (extra?: Record<string, string>) => {
    const params = new URLSearchParams();
    if (ticket) params.set('ticket', ticket);
    if (decryptKey) params.set('key', decryptKey);
    if (extra) {
      for (const [k, v] of Object.entries(extra)) {
        params.set(k, v);
      }
    }
    const qs = params.toString();
    return qs ? `?${qs}` : '';
  };

  const formatBytes = (bytes: number) => {
    if (!bytes || bytes === 0) return '0 B';
    const k = 1024;
    const sizes = ['B', 'KB', 'MB', 'GB', 'TB'];
    const i = Math.floor(Math.log(bytes) / Math.log(k));
    return parseFloat((bytes / Math.pow(k, i)).toFixed(1)) + ' ' + sizes[i];
  };

  return (
    <div className="max-w-4xl mx-auto space-y-6">
      <div className="p-6 rounded-xl border border-surface-200 dark:border-surface-800 bg-white dark:bg-surface-900 space-y-6">
        <div>
          <h2 className="font-bold text-lg">Receive LAN Payload</h2>
          <p className="text-xs text-surface-500">Enter a 4-digit PIN code or direct share token.</p>
        </div>

        <div className="grid grid-cols-1 md:grid-cols-2 gap-8 items-start">
          {/* Keypad */}
          <div className="flex flex-col items-center gap-4">
            <div className="w-full max-w-xs flex flex-col items-center gap-3">
              <span className="text-xs uppercase font-mono tracking-widest text-surface-500">
                Enter 4-Digit PIN
              </span>

              {/* PIN Display */}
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

              {/* Numeric Keypad Grid */}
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

          {/* Token Lookup & Quick Actions */}
          <div className="space-y-4">
            <div className="p-4 rounded-xl border border-surface-200 dark:border-surface-800 bg-surface-50 dark:bg-surface-950 space-y-3">
              <span className="text-xs font-semibold text-surface-700 dark:text-surface-300">
                Or Lookup by Share Token
              </span>
              <div className="flex gap-2">
                <input
                  type="text"
                  placeholder="e.g. 10-char token"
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

            {/* Resolved Share Inspection & Download / Clipboard */}
            {shareData && (
              <div className="p-5 rounded-xl border border-emerald-500/30 bg-emerald-500/5 dark:bg-emerald-950/20 space-y-4">
                <div className="flex items-center justify-between">
                  <div className="flex items-center gap-2">
                    {shareData.mode === 'clipboard' ? (
                      <Clipboard size={20} className="text-emerald-500" />
                    ) : (
                      <FileArchive size={20} className="text-emerald-500" />
                    )}
                    <div>
                      <h3 className="font-bold text-sm text-emerald-950 dark:text-emerald-100">
                        {shareData.title}
                      </h3>
                      <p className="text-[11px] text-surface-500 font-mono">
                        Token: {shareData.token} {shareData.pin ? `• PIN: ${shareData.pin}` : ''}
                      </p>
                    </div>
                  </div>
                  <span className="px-2 py-0.5 rounded text-[10px] uppercase font-bold bg-emerald-500/20 text-emerald-600 dark:text-emerald-400 border border-emerald-500/30">
                    {shareData.locked ? 'Locked' : 'Active'}
                  </span>
                </div>

                {/* Locked / Password Gate */}
                {shareData.locked ? (
                  <form onSubmit={handleUnlockShare} className="space-y-3 pt-2 border-t border-emerald-500/20">
                    <div className="flex items-center gap-2 text-xs text-amber-600 dark:text-amber-400 font-medium">
                      <Lock size={14} />
                      <span>This payload requires authentication or approval to unlock.</span>
                    </div>
                    <input
                      type="password"
                      placeholder="Enter access password..."
                      value={unlockPassword}
                      onChange={(e) => setUnlockPassword(e.target.value)}
                      className="w-full px-3 py-1.5 text-xs rounded-lg border border-surface-300 dark:border-surface-700 bg-white dark:bg-surface-900 focus:outline-none focus:border-emerald-500"
                    />
                    <button
                      type="submit"
                      className="w-full py-2 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white font-semibold text-xs"
                    >
                      Unlock Payload
                    </button>
                  </form>
                ) : shareData.mode === 'clipboard' && shareData.clipboard ? (
                  /* Clipboard Viewer */
                  <div className="space-y-3 pt-2 border-t border-emerald-500/20">
                    <div className="flex items-center justify-between text-xs">
                      <span className="font-medium text-surface-700 dark:text-surface-300 flex items-center gap-1.5">
                        <Clipboard size={13} className="text-emerald-500" />
                        Shared Clipboard Snippet ({shareData.clipboard.char_count} chars)
                      </span>
                    </div>
                    <pre className="p-3 rounded-lg bg-white/80 dark:bg-surface-900/80 border border-emerald-500/20 text-xs font-mono max-h-60 overflow-y-auto whitespace-pre-wrap select-all break-words">
                      {shareData.clipboard.text}
                    </pre>
                    <button
                      onClick={async () => {
                        const ok = await copyTextToClipboard(shareData.clipboard!.text);
                        if (ok) {
                          setCopiedClip(true);
                          setTimeout(() => setCopiedClip(false), 1600);
                        }
                      }}
                      className="w-full py-2 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white font-semibold text-xs flex items-center justify-center gap-2 shadow-sm transition-colors"
                    >
                      {copiedClip ? <Check size={14} /> : <Copy size={14} />}
                      {copiedClip ? 'Copied to Clipboard' : 'Copy Clipboard Text'}
                    </button>
                  </div>
                ) : (
                  /* File Payload Viewer & Downloads */
                  <div className="space-y-3 pt-2 border-t border-emerald-500/20">
                    {(shareData.files?.length || manifest?.files?.length) ? (
                      <div className="space-y-2">
                        <div className="text-xs font-medium text-surface-700 dark:text-surface-300">
                          Files ({shareData.files?.length || manifest?.total_files || 0}
                          {manifest?.total_size ? `, ${formatBytes(manifest.total_size)}` : ''})
                        </div>
                        <div className="max-h-44 overflow-y-auto space-y-1.5">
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
                                <a
                                  href={`/api/shares/${shareData.token}/files/${f.id}/stream${buildQueryParams({ download: 'true' })}`}
                                  className="px-2 py-1 rounded bg-emerald-600 hover:bg-emerald-700 text-white text-[11px] font-semibold flex items-center gap-1"
                                >
                                  <Download size={11} /> Get
                                </a>
                              </div>
                            </div>
                          ))}
                        </div>
                      </div>
                    ) : null}

                    <a
                      href={`/api/shares/${shareData.token}/zip${buildQueryParams()}`}
                      className="w-full py-2 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white font-semibold text-xs flex items-center justify-center gap-2 shadow-sm transition-colors"
                    >
                      <Download size={14} /> Download ZIP Archive
                    </a>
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
