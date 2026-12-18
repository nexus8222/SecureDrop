import React, { useState, useEffect, useCallback } from 'react';
import {
  Clipboard,
  Plus,
  Trash2,
  Copy,
  Check,
  Globe,
  Users,
  User,
  RefreshCw,
  Send,
  Key,
  UserPlus,
  X,
  Lock,
} from 'lucide-react';
import { api, copyTextToClipboard } from '../api';
import { AuthStatus, ClipboardItem, GroupItem } from '../types';

interface ClipboardTerminalProps {
  auth: AuthStatus | null;
}

export const ClipboardTerminal: React.FC<ClipboardTerminalProps> = ({ auth }) => {
  const isLoggedIn = Boolean(auth?.authenticated);

  const [items, setItems] = useState<ClipboardItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [filterMode, setFilterMode] = useState<'all' | 'public' | 'private' | 'mine'>('all');
  const [copiedId, setCopiedId] = useState<string | null>(null);

  // Interactive Paste / Share Prompt State
  const [showSharePrompt, setShowSharePrompt] = useState(false);
  const [pasteBoxValue, setPasteBoxValue] = useState('');
  const [newText, setNewText] = useState('');
  const [expiresSeconds, setExpiresSeconds] = useState(3600);
  const [shareMode, setShareMode] = useState<'public' | 'group' | 'direct'>('public');
  const [submitting, setSubmitting] = useState(false);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);

  // Group & Direct User Target State (Logged-in users only)
  const [groups, setGroups] = useState<GroupItem[]>([]);
  const [selectedGroupId, setSelectedGroupId] = useState('');
  const [showQuickGroupCreate, setShowQuickGroupCreate] = useState(false);
  const [newGroupName, setNewGroupName] = useState('');
  const [newGroupMembers, setNewGroupMembers] = useState('');

  const [userSearchQuery, setUserSearchQuery] = useState('');
  const [userSearchResults, setUserSearchResults] = useState<any[]>([]);
  const [selectedUsernames, setSelectedUsernames] = useState<string[]>([]);

  const fetchClipboard = useCallback(async () => {
    setLoading(true);
    try {
      const res = await api.listClipboard();
      setItems(res.items || []);
    } catch {
      // keep current list on transient error
    } finally {
      setLoading(false);
    }
  }, []);

  const fetchGroups = useCallback(async () => {
    if (!isLoggedIn) {
      setGroups([]);
      return;
    }
    try {
      const res = await api.listGroups();
      setGroups(res.groups || []);
    } catch {}
  }, [isLoggedIn]);

  useEffect(() => {
    fetchClipboard();
    fetchGroups();
    if (!isLoggedIn) {
      setShareMode('public');
      if (filterMode === 'private') setFilterMode('all');
    }
  }, [auth?.user?.id, isLoggedIn, fetchClipboard, fetchGroups]);

  // Real-time WebSocket updates for LAN shared clipboard
  useEffect(() => {
    const protocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
    const wsUrl = `${protocol}//${window.location.host}/ws`;
    let ws: WebSocket | null = null;

    try {
      ws = new WebSocket(wsUrl);
      ws.onmessage = (event) => {
        try {
          const data = JSON.parse(event.data);
          if (data.type === 'clipboard_shared' && data.item) {
            const incoming: ClipboardItem = data.item;
            setItems((prev) => {
              const filtered = prev.filter((x) => x.id !== incoming.id);
              return [incoming, ...filtered];
            });
          } else if (data.type === 'clipboard_deleted' && data.id) {
            setItems((prev) => prev.filter((x) => x.id !== data.id));
          }
        } catch {}
      };
    } catch {}

    return () => {
      if (ws) ws.close();
    };
  }, []);

  // Global paste detector when on the Clipboard view -> triggers Interactive Share Prompt
  useEffect(() => {
    const onGlobalPaste = (e: ClipboardEvent) => {
      if (showSharePrompt) return;
      const activeEl = document.activeElement;
      const tag = activeEl?.tagName?.toLowerCase();
      const isQuickPasteBox = activeEl?.getAttribute('data-quick-paste') === 'true';
      if ((tag === 'input' || tag === 'textarea') && !isQuickPasteBox) {
        return;
      }
      const pasted = e.clipboardData?.getData('text');
      if (pasted && pasted.trim()) {
        e.preventDefault();
        openPromptWithText(pasted);
      }
    };
    window.addEventListener('paste', onGlobalPaste);
    return () => window.removeEventListener('paste', onGlobalPaste);
  }, [showSharePrompt, isLoggedIn]);

  // Debounced user search for Direct User sharing
  useEffect(() => {
    if (!isLoggedIn || !userSearchQuery.trim()) {
      setUserSearchResults([]);
      return;
    }
    const timer = setTimeout(() => {
      api.searchUsers(userSearchQuery.trim())
        .then((res) => {
          const myUsername = auth?.user?.username?.toLowerCase();
          setUserSearchResults(
            (res.users || []).filter((u: any) => u.username?.toLowerCase() !== myUsername)
          );
        })
        .catch(() => {});
    }, 200);
    return () => clearTimeout(timer);
  }, [userSearchQuery, isLoggedIn, auth?.user?.username]);

  const openPromptWithText = (text: string) => {
    setNewText(text);
    setPasteBoxValue('');
    setShareMode('public');
    setErrorMsg(null);
    setShowSharePrompt(true);
  };

  const handleQuickPasteInput = (e: React.ClipboardEvent<HTMLInputElement>) => {
    const pasted = e.clipboardData?.getData('text');
    if (pasted && pasted.trim()) {
      e.preventDefault();
      openPromptWithText(pasted);
    }
  };

  const handleReadSystemClipboard = async () => {
    try {
      if (navigator.clipboard && navigator.clipboard.readText) {
        const txt = await navigator.clipboard.readText();
        if (txt && txt.trim()) {
          openPromptWithText(txt);
          return;
        }
      }
    } catch {}
    openPromptWithText('');
  };

  const handleQuickCreateGroup = async () => {
    if (!newGroupName.trim()) return;
    setErrorMsg(null);
    try {
      const res = await api.createGroup(newGroupName.trim(), 'Clipboard collaboration group');
      const members = newGroupMembers
        .split(',')
        .map((m) => m.trim())
        .filter(Boolean);
      for (const uname of members) {
        try {
          await api.addGroupMember(res.group_id, uname);
        } catch {}
      }
      await fetchGroups();
      setSelectedGroupId(res.group_id);
      setNewGroupName('');
      setNewGroupMembers('');
      setShowQuickGroupCreate(false);
    } catch (err: any) {
      setErrorMsg(err.message || 'Could not create group');
    }
  };

  const handleShareSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!newText.trim()) return;
    setErrorMsg(null);

    if (shareMode === 'group' && !selectedGroupId) {
      setErrorMsg('Please select a group or create one below.');
      return;
    }
    if (shareMode === 'direct' && selectedUsernames.length === 0) {
      setErrorMsg('Please search and select at least one recipient username.');
      return;
    }

    setSubmitting(true);
    try {
      const res = await api.createClipboard({
        text: newText.trim(),
        expires_seconds: expiresSeconds,
        share_mode: isLoggedIn ? shareMode : 'public',
        group_id: shareMode === 'group' ? selectedGroupId : undefined,
        recipient_usernames: shareMode === 'direct' ? selectedUsernames : [],
      });

      if (res.item) {
        setItems((prev) => [res.item, ...prev.filter((x) => x.id !== res.item.id)]);
      } else {
        await fetchClipboard();
      }

      setNewText('');
      setSelectedUsernames([]);
      setUserSearchQuery('');
      setShowSharePrompt(false);
    } catch (err: any) {
      setErrorMsg(err.message || 'Failed to share clipboard');
    } finally {
      setSubmitting(false);
    }
  };

  const handleDeleteNote = async (id: string) => {
    try {
      await api.deleteClipboardItem(id);
      setItems((prev) => prev.filter((i) => i.id !== id));
    } catch (err: any) {
      alert(`Delete failed: ${err.message}`);
    }
  };

  const handleCopy = async (id: string, text: string) => {
    const ok = await copyTextToClipboard(text);
    if (ok) {
      setCopiedId(id);
      setTimeout(() => {
        setCopiedId((curr) => (curr === id ? null : curr));
      }, 1600);
    }
  };

  const visibleItems = items.filter((item) => {
    if (filterMode === 'public') return (item.share_mode || 'public') === 'public';
    if (filterMode === 'private') return item.share_mode === 'group' || item.share_mode === 'direct';
    if (filterMode === 'mine') return Boolean(item.is_owner);
    return true;
  });

  return (
    <div className="space-y-6">
      <div className="p-6 rounded-xl border border-surface-200 dark:border-surface-800 bg-white dark:bg-surface-900 space-y-5">
        {/* Header */}
        <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3">
          <div>
            <h2 className="font-bold text-lg">Network Shared Clipboard</h2>
            <p className="text-xs text-surface-500">
              Press Ctrl+V (or Cmd+V) anywhere here to instantly share clipboard text publicly across the LAN
              {isLoggedIn ? ', with a group, or directly to selected users.' : '.'}
            </p>
          </div>
          <div className="flex items-center gap-2">
            <button
              onClick={fetchClipboard}
              className="flex items-center gap-1.5 px-3 py-1.5 rounded-lg border border-surface-300 dark:border-surface-700 text-xs font-medium hover:bg-surface-100 dark:hover:bg-surface-800 transition-colors"
            >
              <RefreshCw size={13} className={loading ? 'animate-spin' : ''} /> Sync
            </button>
            <button
              onClick={handleReadSystemClipboard}
              className="flex items-center gap-1.5 px-3 py-1.5 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white text-xs font-semibold shadow-sm transition-colors"
            >
              <Plus size={14} /> Share Clipboard
            </button>
          </div>
        </div>

        {/* Interactive Quick Paste Capture Bar */}
        <div className="p-3 rounded-xl border-2 border-dashed border-emerald-500/30 bg-emerald-500/5 flex flex-col sm:flex-row items-stretch sm:items-center gap-2">
          <div className="flex items-center gap-2 text-xs font-medium text-emerald-700 dark:text-emerald-400 shrink-0 px-1">
            <Clipboard size={15} />
            <span>Quick Paste:</span>
          </div>
          <input
            type="text"
            data-quick-paste="true"
            value={pasteBoxValue}
            onChange={(e) => {
              const v = e.target.value;
              setPasteBoxValue(v);
            }}
            onPaste={handleQuickPasteInput}
            onKeyDown={(e) => {
              if (e.key === 'Enter' && pasteBoxValue.trim()) {
                e.preventDefault();
                openPromptWithText(pasteBoxValue);
              }
            }}
            placeholder="Click here and paste (Ctrl+V / Cmd+V) or type & hit Enter to choose who receives it..."
            className="flex-1 px-3 py-1.5 text-xs rounded-lg border border-surface-200 dark:border-surface-800 bg-white dark:bg-surface-950 focus:outline-none focus:border-emerald-500 font-mono"
          />
          {pasteBoxValue.trim() && (
            <button
              type="button"
              onClick={() => openPromptWithText(pasteBoxValue)}
              className="px-3 py-1.5 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white text-xs font-semibold"
            >
              Choose Target
            </button>
          )}
        </div>

        {/* Filter Bar */}
        <div className="flex flex-wrap items-center justify-between gap-2 pt-1">
          <div className="flex items-center gap-1 p-1 bg-surface-100 dark:bg-surface-800 rounded-lg text-xs font-medium">
            <button
              onClick={() => setFilterMode('all')}
              className={`px-3 py-1 rounded-md transition-colors ${
                filterMode === 'all'
                  ? 'bg-white dark:bg-surface-900 shadow-sm text-surface-900 dark:text-surface-100'
                  : 'text-surface-500 hover:text-surface-900 dark:hover:text-surface-200'
              }`}
            >
              All ({items.length})
            </button>
            <button
              onClick={() => setFilterMode('public')}
              className={`px-3 py-1 rounded-md transition-colors ${
                filterMode === 'public'
                  ? 'bg-white dark:bg-surface-900 shadow-sm text-surface-900 dark:text-surface-100'
                  : 'text-surface-500 hover:text-surface-900 dark:hover:text-surface-200'
              }`}
            >
              Public LAN
            </button>
            {isLoggedIn && (
              <button
                onClick={() => setFilterMode('private')}
                className={`px-3 py-1 rounded-md transition-colors ${
                  filterMode === 'private'
                    ? 'bg-white dark:bg-surface-900 shadow-sm text-surface-900 dark:text-surface-100'
                    : 'text-surface-500 hover:text-surface-900 dark:hover:text-surface-200'
                }`}
              >
                Group / Direct
              </button>
            )}
            <button
              onClick={() => setFilterMode('mine')}
              className={`px-3 py-1 rounded-md transition-colors ${
                filterMode === 'mine'
                  ? 'bg-white dark:bg-surface-900 shadow-sm text-surface-900 dark:text-surface-100'
                  : 'text-surface-500 hover:text-surface-900 dark:hover:text-surface-200'
              }`}
            >
              My Shares
            </button>
          </div>
          <span className="text-[11px] font-mono text-surface-500">
            Live sync active
          </span>
        </div>

        {/* Clipboard Feed Grid */}
        {loading && items.length === 0 ? (
          <div className="py-12 text-center text-xs text-surface-500 font-mono">
            Syncing network clipboard feed...
          </div>
        ) : visibleItems.length === 0 ? (
          <div className="py-12 border-2 border-dashed border-surface-200 dark:border-surface-800 rounded-xl text-center space-y-2">
            <Clipboard size={28} className="mx-auto text-surface-400" />
            <p className="text-sm font-medium">No Shared Clipboard Items</p>
            <p className="text-xs text-surface-500">
              Paste text anywhere on this screen to share it publicly across the LAN
              {isLoggedIn ? ' or privately with your group / contacts.' : '.'}
            </p>
          </div>
        ) : (
          <div className="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-3 gap-4">
            {visibleItems.map((item) => {
              const mode = item.share_mode || 'public';
              return (
                <div
                  key={item.id}
                  className="p-4 rounded-xl border border-surface-200 dark:border-surface-800 bg-surface-50 dark:bg-surface-950 flex flex-col justify-between gap-3"
                >
                  {/* Scope & Sender Header */}
                  <div className="flex items-center justify-between gap-2 text-[11px]">
                    <span className="font-semibold text-surface-700 dark:text-surface-300 truncate flex items-center gap-1">
                      <User size={11} className="text-surface-400 shrink-0" />
                      {item.sender_name || 'LAN Peer'}
                    </span>

                    {mode === 'public' && (
                      <span className="inline-flex items-center gap-1 px-2 py-0.5 rounded bg-emerald-500/10 text-emerald-600 dark:text-emerald-400 border border-emerald-500/20 font-medium shrink-0">
                        <Globe size={10} /> Public LAN
                      </span>
                    )}
                    {mode === 'group' && (
                      <span className="inline-flex items-center gap-1 px-2 py-0.5 rounded bg-blue-500/10 text-blue-600 dark:text-blue-400 border border-blue-500/20 font-medium truncate max-w-[140px]">
                        <Users size={10} className="shrink-0" /> {item.group_name || 'Group'}
                      </span>
                    )}
                    {mode === 'direct' && (
                      <span
                        className="inline-flex items-center gap-1 px-2 py-0.5 rounded bg-violet-500/10 text-violet-600 dark:text-violet-400 border border-violet-500/20 font-medium truncate max-w-[150px]"
                        title={(item.target_usernames || []).join(', ')}
                      >
                        <Lock size={10} className="shrink-0" />
                        {item.target_usernames?.length ? `To: ${item.target_usernames.join(', ')}` : 'Direct'}
                      </span>
                    )}
                  </div>

                  {/* Text Body */}
                  <div className="p-3 rounded-lg bg-white dark:bg-surface-900 border border-surface-200 dark:border-surface-800 text-xs font-mono max-h-40 overflow-y-auto whitespace-pre-wrap select-all break-words">
                    {item.text}
                  </div>

                  {/* Footer Actions */}
                  <div className="flex items-center justify-between text-xs text-surface-500 pt-2 border-t border-surface-200 dark:border-surface-800">
                    <div className="flex items-center gap-2 text-[10px] font-mono">
                      <span>
                        {new Date(item.created_at * 1000).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}
                      </span>
                      {item.pin && (
                        <button
                          onClick={() => handleCopy(`${item.id}_pin`, item.pin!)}
                          className="inline-flex items-center gap-1 px-1.5 py-0.5 rounded bg-surface-200/70 dark:bg-surface-800 text-surface-700 dark:text-surface-300 hover:text-emerald-500"
                          title="Copy 4-digit PIN"
                        >
                          <Key size={9} /> {copiedId === `${item.id}_pin` ? 'Copied' : item.pin}
                        </button>
                      )}
                    </div>

                    <div className="flex items-center gap-1">
                      <button
                        onClick={() => handleCopy(item.id, item.text)}
                        className="flex items-center gap-1 px-2 py-1 rounded-lg border border-surface-300 dark:border-surface-700 hover:bg-surface-200 dark:hover:bg-surface-800 text-surface-700 dark:text-surface-300 text-[11px] font-medium transition-colors"
                        title="Copy to clipboard"
                      >
                        {copiedId === item.id ? (
                          <>
                            <Check size={12} className="text-emerald-500" /> Copied
                          </>
                        ) : (
                          <>
                            <Copy size={12} /> Copy
                          </>
                        )}
                      </button>
                      {item.can_delete && (
                        <button
                          onClick={() => handleDeleteNote(item.id)}
                          className="p-1.5 rounded-lg border border-rose-500/20 bg-rose-500/10 hover:bg-rose-500/20 text-rose-600 dark:text-rose-400"
                          title="Delete snippet"
                        >
                          <Trash2 size={13} />
                        </button>
                      )}
                    </div>
                  </div>
                </div>
              );
            })}
          </div>
        )}
      </div>

      {/* Interactive Paste & Target Prompt Modal */}
      {showSharePrompt && (
        <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/60 backdrop-blur-sm">
          <form
            onSubmit={handleShareSubmit}
            className="bg-white dark:bg-surface-900 border border-surface-200 dark:border-surface-800 rounded-2xl p-6 max-w-lg w-full space-y-4 shadow-2xl max-h-[90vh] overflow-y-auto"
          >
            <div className="flex items-center justify-between">
              <div>
                <h3 className="font-bold text-base flex items-center gap-2">
                  <Send size={16} className="text-emerald-500" />
                  Share Clipboard Content
                </h3>
                <p className="text-[11px] text-surface-500">
                  Choose who on the network should receive this pasted snippet.
                </p>
              </div>
              <button
                type="button"
                onClick={() => setShowSharePrompt(false)}
                className="p-1 text-surface-400 hover:text-surface-900 dark:hover:text-surface-100"
              >
                <X size={18} />
              </button>
            </div>

            {errorMsg && (
              <div className="p-2.5 rounded-lg bg-rose-500/10 border border-rose-500/20 text-rose-600 dark:text-rose-400 text-xs">
                {errorMsg}
              </div>
            )}

            {/* Text Preview / Editor */}
            <div>
              <div className="flex items-center justify-between mb-1">
                <label className="text-xs font-medium text-surface-600 dark:text-surface-400">
                  Clipboard Payload
                </label>
                <span className="text-[10px] font-mono text-surface-400">
                  {newText.length} chars
                </span>
              </div>
              <textarea
                required
                rows={4}
                autoFocus
                placeholder="Paste code, links, private tokens, or notes..."
                value={newText}
                onChange={(e) => setNewText(e.target.value)}
                className="w-full p-3 text-xs rounded-lg border border-surface-300 dark:border-surface-700 bg-surface-50 dark:bg-surface-950 font-mono focus:outline-none focus:border-emerald-500"
              />
            </div>

            {/* Interactive Share Target Selector */}
            <div className="space-y-2">
              <label className="block text-xs font-semibold text-surface-700 dark:text-surface-300">
                Who do you want to share with?
              </label>

              <div className={`grid gap-2 ${isLoggedIn ? 'grid-cols-3' : 'grid-cols-1'}`}>
                <button
                  type="button"
                  onClick={() => setShareMode('public')}
                  className={`p-2.5 rounded-xl border text-left transition-all flex items-center gap-2 ${
                    shareMode === 'public'
                      ? 'border-emerald-500 bg-emerald-500/10 text-emerald-700 dark:text-emerald-300'
                      : 'border-surface-200 dark:border-surface-800 hover:bg-surface-50 dark:hover:bg-surface-800/50 text-surface-600 dark:text-surface-400'
                  }`}
                >
                  <Globe size={16} className="shrink-0" />
                  <div>
                    <div className="text-xs font-bold">Public</div>
                    <div className="text-[10px] opacity-80">Entire LAN</div>
                  </div>
                </button>

                {/* Group & Direct User options ONLY rendered for logged-in users */}
                {isLoggedIn && (
                  <>
                    <button
                      type="button"
                      onClick={() => setShareMode('group')}
                      className={`p-2.5 rounded-xl border text-left transition-all flex items-center gap-2 ${
                        shareMode === 'group'
                          ? 'border-blue-500 bg-blue-500/10 text-blue-700 dark:text-blue-300'
                          : 'border-surface-200 dark:border-surface-800 hover:bg-surface-50 dark:hover:bg-surface-800/50 text-surface-600 dark:text-surface-400'
                      }`}
                    >
                      <Users size={16} className="shrink-0" />
                      <div>
                        <div className="text-xs font-bold">Group</div>
                        <div className="text-[10px] opacity-80">Team circle</div>
                      </div>
                    </button>

                    <button
                      type="button"
                      onClick={() => setShareMode('direct')}
                      className={`p-2.5 rounded-xl border text-left transition-all flex items-center gap-2 ${
                        shareMode === 'direct'
                          ? 'border-violet-500 bg-violet-500/10 text-violet-700 dark:text-violet-300'
                          : 'border-surface-200 dark:border-surface-800 hover:bg-surface-50 dark:hover:bg-surface-800/50 text-surface-600 dark:text-surface-400'
                      }`}
                    >
                      <User size={16} className="shrink-0" />
                      <div>
                        <div className="text-xs font-bold">Direct User</div>
                        <div className="text-[10px] opacity-80">Pick people</div>
                      </div>
                    </button>
                  </>
                )}
              </div>

              {!isLoggedIn && (
                <p className="text-[11px] text-surface-500 bg-surface-100 dark:bg-surface-800/60 px-3 py-2 rounded-lg">
                  Guest mode shares to Public LAN Network (with a 4-digit PIN). Sign in to unlock private Group and Direct User sharing.
                </p>
              )}

              {/* Group Picker & Inline Quick Group Creation (Logged-in only) */}
              {isLoggedIn && shareMode === 'group' && (
                <div className="p-3 rounded-xl border border-blue-500/20 bg-blue-500/5 space-y-2.5">
                  <div className="flex items-center justify-between">
                    <span className="text-xs font-semibold text-blue-700 dark:text-blue-300">
                      Select Target Group
                    </span>
                    <button
                      type="button"
                      onClick={() => setShowQuickGroupCreate(!showQuickGroupCreate)}
                      className="text-[11px] font-medium text-blue-600 dark:text-blue-400 hover:underline flex items-center gap-1"
                    >
                      <UserPlus size={12} /> {showQuickGroupCreate ? 'Cancel' : 'New Group'}
                    </button>
                  </div>

                  {groups.length > 0 ? (
                    <select
                      value={selectedGroupId}
                      onChange={(e) => setSelectedGroupId(e.target.value)}
                      className="w-full px-3 py-1.5 text-xs rounded-lg border border-surface-300 dark:border-surface-700 bg-white dark:bg-surface-950 focus:outline-none focus:border-blue-500"
                    >
                      <option value="">Choose a group...</option>
                      {groups.map((g) => (
                        <option key={g.id} value={g.id}>
                          {g.name} ({g.member_count || 1} members)
                        </option>
                      ))}
                    </select>
                  ) : (
                    <p className="text-[11px] text-surface-500">
                      No groups found yet. Create a group below to share directly with team members.
                    </p>
                  )}

                  {(showQuickGroupCreate || groups.length === 0) && (
                    <div className="pt-2 border-t border-blue-500/20 space-y-2">
                      <input
                        type="text"
                        placeholder="Group name (e.g. Ops Team)"
                        value={newGroupName}
                        onChange={(e) => setNewGroupName(e.target.value)}
                        className="w-full px-2.5 py-1.5 text-xs rounded-lg border border-surface-300 dark:border-surface-700 bg-white dark:bg-surface-950"
                      />
                      <input
                        type="text"
                        placeholder="Add usernames (comma-separated, optional)"
                        value={newGroupMembers}
                        onChange={(e) => setNewGroupMembers(e.target.value)}
                        className="w-full px-2.5 py-1.5 text-xs rounded-lg border border-surface-300 dark:border-surface-700 bg-white dark:bg-surface-950"
                      />
                      <button
                        type="button"
                        onClick={handleQuickCreateGroup}
                        disabled={!newGroupName.trim()}
                        className="px-3 py-1 rounded-lg bg-blue-600 hover:bg-blue-700 disabled:opacity-40 text-white text-xs font-semibold"
                      >
                        Create & Select Group
                      </button>
                    </div>
                  )}
                </div>
              )}

              {/* Direct Users Search & Multi-Select (Logged-in only) */}
              {isLoggedIn && shareMode === 'direct' && (
                <div className="p-3 rounded-xl border border-violet-500/20 bg-violet-500/5 space-y-2">
                  <label className="block text-xs font-semibold text-violet-700 dark:text-violet-300">
                    Search Recipients by Username
                  </label>
                  <input
                    type="text"
                    placeholder="Type username (e.g. alice, bob, admin)..."
                    value={userSearchQuery}
                    onChange={(e) => setUserSearchQuery(e.target.value)}
                    className="w-full px-3 py-1.5 text-xs rounded-lg border border-surface-300 dark:border-surface-700 bg-white dark:bg-surface-950 focus:outline-none focus:border-violet-500"
                  />

                  {userSearchResults.length > 0 && (
                    <div className="border border-surface-200 dark:border-surface-800 rounded-lg p-1 bg-white dark:bg-surface-950 max-h-28 overflow-y-auto space-y-1">
                      {userSearchResults.map((u) => (
                        <button
                          key={u.id}
                          type="button"
                          onClick={() => {
                            if (!selectedUsernames.includes(u.username)) {
                              setSelectedUsernames([...selectedUsernames, u.username]);
                            }
                            setUserSearchQuery('');
                            setUserSearchResults([]);
                          }}
                          className="w-full text-left px-2.5 py-1 text-xs hover:bg-surface-100 dark:hover:bg-surface-800 rounded flex justify-between"
                        >
                          <span className="font-mono font-medium">{u.username}</span>
                          <span className="text-[10px] text-surface-500 uppercase">{u.role}</span>
                        </button>
                      ))}
                    </div>
                  )}

                  {selectedUsernames.length > 0 && (
                    <div className="flex flex-wrap gap-1.5 pt-1">
                      {selectedUsernames.map((uname) => (
                        <span
                          key={uname}
                          className="inline-flex items-center gap-1 px-2.5 py-0.5 rounded-full text-[11px] font-mono bg-violet-500/15 text-violet-700 dark:text-violet-300 border border-violet-500/30"
                        >
                          {uname}
                          <button
                            type="button"
                            onClick={() => setSelectedUsernames(selectedUsernames.filter((x) => x !== uname))}
                            className="hover:text-rose-500 font-bold"
                          >
                            ×
                          </button>
                        </span>
                      ))}
                    </div>
                  )}
                </div>
              )}
            </div>

            {/* Expiry Selector */}
            <div>
              <label className="block text-xs font-medium text-surface-600 dark:text-surface-400 mb-1">
                Auto-Expire After
              </label>
              <select
                value={expiresSeconds}
                onChange={(e) => setExpiresSeconds(Number(e.target.value))}
                className="w-full px-3 py-1.5 text-xs rounded-lg border border-surface-300 dark:border-surface-700 bg-surface-50 dark:bg-surface-950 focus:outline-none focus:border-emerald-500"
              >
                <option value={600}>10 Minutes</option>
                <option value={3600}>1 Hour</option>
                <option value={86400}>24 Hours</option>
              </select>
            </div>

            <div className="flex gap-2 pt-1">
              <button
                type="button"
                onClick={() => setShowSharePrompt(false)}
                className="flex-1 py-2 rounded-lg border border-surface-300 dark:border-surface-700 text-xs font-medium hover:bg-surface-100 dark:hover:bg-surface-800"
              >
                Cancel
              </button>
              <button
                type="submit"
                disabled={submitting || !newText.trim()}
                className="flex-1 py-2 rounded-lg bg-emerald-600 hover:bg-emerald-700 disabled:opacity-50 text-white font-semibold text-xs shadow-sm flex items-center justify-center gap-1.5"
              >
                <Send size={13} />
                {submitting ? 'Sharing...' : `Share (${shareMode === 'public' ? 'Public LAN' : shareMode === 'group' ? 'Group' : 'Direct'})`}
              </button>
            </div>
          </form>
        </div>
      )}
    </div>
  );
};
