import React, { useState, useEffect } from 'react';
import {
  Inbox,
  Download,
  Users,
  Clock,
  ExternalLink,
  RefreshCw,
  Clipboard,
  Copy,
  Check,
  X,
} from 'lucide-react';
import { api, copyTextToClipboard } from '../api';
import { DirectShareInboxItem } from '../types';

export const DirectSharesTerminal: React.FC = () => {
  const [shares, setShares] = useState<DirectShareInboxItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [activeClip, setActiveClip] = useState<{ title: string; sender: string; text: string } | null>(null);
  const [copiedClip, setCopiedClip] = useState(false);

  const fetchInbox = async () => {
    setLoading(true);
    try {
      const res = await api.listDirectInbox();
      setShares(res.shares || []);
    } catch {
      // offline / guest
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    fetchInbox();

    const protocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
    const wsUrl = `${protocol}//${window.location.host}/ws`;
    let ws: WebSocket | null = null;
    try {
      ws = new WebSocket(wsUrl);
      ws.onmessage = (event) => {
        try {
          const data = JSON.parse(event.data);
          if (data.type === 'direct_share_received') {
            fetchInbox();
          }
        } catch {}
      };
    } catch {}
    return () => {
      if (ws) ws.close();
    };
  }, []);

  const handleOpenClipboardShare = async (item: DirectShareInboxItem) => {
    try {
      const meta = await api.getShareMeta(item.token);
      if (meta.locked) {
        window.open(`/share/${item.token}`, '_blank', 'noopener,noreferrer');
        return;
      }
      setActiveClip({
        title: item.title,
        sender: item.sender_name,
        text: meta.clipboard?.text || '(Empty clipboard item)',
      });
      setCopiedClip(false);
    } catch (err: any) {
      alert(`Failed to load clipboard share: ${err.message}`);
    }
  };

  const formatTime = (ts: number) => {
    const d = new Date(ts * 1000);
    return d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' }) + ' ' + d.toLocaleDateString();
  };

  return (
    <div className="space-y-6">
      <div className="p-6 rounded-xl border border-surface-200 dark:border-surface-800 bg-white dark:bg-surface-900 space-y-4">
        <div className="flex items-center justify-between">
          <div>
            <h2 className="font-bold text-lg">Direct Shares Inbox</h2>
            <p className="text-xs text-surface-500">
              Files and clipboard snippets dispatched directly to your account or your collaborative groups.
            </p>
          </div>
          <button
            onClick={fetchInbox}
            className="flex items-center gap-1.5 px-3 py-1.5 rounded-lg border border-surface-300 dark:border-surface-700 text-xs font-medium hover:bg-surface-100 dark:hover:bg-surface-800 transition-colors"
          >
            <RefreshCw size={13} className={loading ? 'animate-spin' : ''} /> Refresh
          </button>
        </div>

        {loading ? (
          <div className="py-12 text-center text-xs text-surface-500 font-mono">
            Loading inbox items...
          </div>
        ) : shares.length === 0 ? (
          <div className="py-12 flex flex-col items-center justify-center gap-3 text-center border-2 border-dashed border-surface-200 dark:border-surface-800 rounded-xl">
            <Inbox size={32} className="text-surface-400" />
            <div className="space-y-1">
              <p className="font-semibold text-sm">Inbox is Clear</p>
              <p className="text-xs text-surface-500">
                No active direct transfers assigned to your account or groups right now.
              </p>
            </div>
          </div>
        ) : (
          <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
            {shares.map((item) => {
              const isClipboard = item.mode === 'clipboard';
              return (
                <div
                  key={item.direct_share_id}
                  className="p-5 rounded-xl border border-surface-200 dark:border-surface-800 bg-surface-50 dark:bg-surface-950 space-y-3"
                >
                  <div className="flex items-center justify-between gap-2">
                    <div className="flex items-center gap-2 min-w-0">
                      <span className={`w-2 h-2 rounded-full shrink-0 ${isClipboard ? 'bg-violet-500' : 'bg-emerald-500'}`}></span>
                      <h3 className="font-bold text-sm text-surface-900 dark:text-surface-100 truncate">
                        {item.title}
                      </h3>
                    </div>
                    <div className="flex items-center gap-1.5 shrink-0">
                      {isClipboard && (
                        <span className="inline-flex items-center gap-1 px-2 py-0.5 rounded text-[10px] font-medium bg-violet-500/10 text-violet-600 dark:text-violet-400 border border-violet-500/20">
                          <Clipboard size={10} /> Text
                        </span>
                      )}
                      {item.group_name && (
                        <span className="inline-flex items-center gap-1 px-2 py-0.5 rounded text-[10px] font-medium bg-blue-500/10 text-blue-600 dark:text-blue-400 border border-blue-500/20">
                          <Users size={11} /> {item.group_name}
                        </span>
                      )}
                    </div>
                  </div>

                  <div className="grid grid-cols-2 gap-2 text-xs font-mono text-surface-600 dark:text-surface-400">
                    <div>
                      <span className="text-[10px] uppercase text-surface-400 block">Sender</span>
                      <span className="font-semibold text-surface-800 dark:text-surface-200">{item.sender_name}</span>
                    </div>
                    <div>
                      <span className="text-[10px] uppercase text-surface-400 block">PIN Code</span>
                      <span className="font-bold text-emerald-600 dark:text-emerald-400">{item.pin}</span>
                    </div>
                  </div>

                  <div className="flex items-center justify-between pt-2 border-t border-surface-200 dark:border-surface-800/60">
                    <span className="text-[10px] text-surface-400 flex items-center gap-1">
                      <Clock size={11} /> {formatTime(item.shared_at)}
                    </span>

                    <div className="flex items-center gap-2">
                      {isClipboard ? (
                        <button
                          onClick={() => handleOpenClipboardShare(item)}
                          className="px-3 py-1.5 rounded-lg bg-violet-600 hover:bg-violet-700 text-white font-medium text-xs flex items-center gap-1 transition-colors"
                        >
                          <Clipboard size={13} /> View Text
                        </button>
                      ) : (
                        <a
                          href={`/api/shares/${item.token}/zip`}
                          className="px-3 py-1.5 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white font-medium text-xs flex items-center gap-1 transition-colors"
                        >
                          <Download size={13} /> Download
                        </a>
                      )}
                      <a
                        href={`/share/${item.token}`}
                        target="_blank"
                        rel="noopener noreferrer"
                        className="p-1.5 rounded-lg border border-surface-300 dark:border-surface-700 hover:bg-surface-200 dark:hover:bg-surface-800 text-surface-600 dark:text-surface-400"
                        title="Inspect share"
                      >
                        <ExternalLink size={13} />
                      </a>
                    </div>
                  </div>
                </div>
              );
            })}
          </div>
        )}
      </div>

      {/* Clipboard Share Viewer Modal */}
      {activeClip && (
        <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/60 backdrop-blur-sm">
          <div className="bg-white dark:bg-surface-900 border border-surface-200 dark:border-surface-800 rounded-2xl p-6 max-w-lg w-full space-y-4 shadow-2xl">
            <div className="flex items-center justify-between">
              <div>
                <h3 className="font-bold text-base">{activeClip.title}</h3>
                <p className="text-xs text-surface-500">From: {activeClip.sender}</p>
              </div>
              <button
                onClick={() => setActiveClip(null)}
                className="p-1 text-surface-400 hover:text-surface-900 dark:hover:text-surface-100"
              >
                <X size={18} />
              </button>
            </div>

            <pre className="p-3 rounded-xl border border-surface-200 dark:border-surface-800 bg-surface-50 dark:bg-surface-950 text-xs font-mono max-h-64 overflow-y-auto whitespace-pre-wrap select-all break-words">
              {activeClip.text}
            </pre>

            <div className="flex gap-2">
              <button
                onClick={() => setActiveClip(null)}
                className="flex-1 py-2 rounded-lg border border-surface-300 dark:border-surface-700 text-xs font-medium hover:bg-surface-100 dark:hover:bg-surface-800"
              >
                Close
              </button>
              <button
                onClick={async () => {
                  const ok = await copyTextToClipboard(activeClip.text);
                  if (ok) {
                    setCopiedClip(true);
                    setTimeout(() => setCopiedClip(false), 1600);
                  }
                }}
                className="flex-1 py-2 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white font-semibold text-xs flex items-center justify-center gap-1.5"
              >
                {copiedClip ? <Check size={14} /> : <Copy size={14} />}
                {copiedClip ? 'Copied to Clipboard' : 'Copy Text'}
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
};
