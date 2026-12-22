import React, { useState, useEffect, useCallback } from 'react';
import {
  Layers,
  Plus,
  Lock,
  Download,
  Upload,
  RefreshCw,
  User,
  FolderOpen,
  Trash2,
} from 'lucide-react';
import { api } from '../api';
import { sha256Hex } from '../crypto';
import { CollabRoom, AuthStatus } from '../types';
import { useWS } from '../ws';

interface LiveRoomsProps {
  auth: AuthStatus | null;
}

export const LiveRoomsTerminal: React.FC<LiveRoomsProps> = ({ auth }) => {
  const { subscribe } = useWS();
  const [rooms, setRooms] = useState<CollabRoom[]>([]);
  const [activeRoom, setActiveRoom] = useState<CollabRoom | null>(null);
  const [activeRoomPin, setActiveRoomPin] = useState<string | undefined>(undefined);
  const [loading, setLoading] = useState(true);
  const [dropProgress, setDropProgress] = useState<number | null>(null);
  const [showCreateModal, setShowCreateModal] = useState(false);

  const [newRoomName, setNewRoomName] = useState('');
  const [newRoomPin, setNewRoomPin] = useState('');

  const fetchRooms = useCallback(async () => {
    setLoading(true);
    try {
      const res = await api.listRooms();
      setRooms(res.rooms || []);
    } catch {
      // ignore
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    fetchRooms();
  }, [fetchRooms]);

  useEffect(() => {
    return subscribe((data) => {
      if (data.type === 'room_created') {
        fetchRooms();
      } else if (data.type === 'room_deleted') {
        fetchRooms();
        setActiveRoom((prev) => (prev && prev.id === data.room_id ? null : prev));
      } else if (data.type === 'room_item_added') {
        setActiveRoom((prev) => {
          if (!prev || data.room_id !== prev.id) return prev;
          if (prev.items?.some((x) => x.id === data.item.id)) return prev;
          return { ...prev, items: [data.item, ...(prev.items || [])] };
        });
      }
    });
  }, [subscribe, fetchRooms]);

  const loadRoomDetails = async (roomId: string, pin?: string) => {
    try {
      const details = await api.getRoom(roomId, pin);
      setActiveRoom(details);
      setActiveRoomPin(pin);
    } catch (err: any) {
      alert(`Could not enter room: ${err.message}`);
    }
  };

  const handleOpenRoom = async (room: CollabRoom) => {
    if (room.has_pin) {
      const entered = prompt(`Enter PIN for "${room.name}":`);
      if (!entered) return;
      loadRoomDetails(room.id, entered);
    } else {
      loadRoomDetails(room.id);
    }
  };

  const handleCreateRoom = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!newRoomName.trim()) return;
    try {
      const pinVal = newRoomPin.trim() || undefined;
      const res = await api.createRoom(newRoomName.trim(), pinVal);
      setShowCreateModal(false);
      setNewRoomName('');
      setNewRoomPin('');
      fetchRooms();
      loadRoomDetails(res.room_id, pinVal);
    } catch (err: any) {
      alert(`Create room failed: ${err.message}`);
    }
  };

  const handleDeleteRoom = async (e: React.MouseEvent, roomId: string) => {
    e.stopPropagation();
    if (!confirm('Delete this room and unlink all dropped items?')) return;
    try {
      await api.deleteRoom(roomId);
      if (activeRoom?.id === roomId) {
        setActiveRoom(null);
        setActiveRoomPin(undefined);
      }
      fetchRooms();
    } catch (err: any) {
      alert(`Could not delete room: ${err.message}`);
    }
  };

  const canDeleteRoom = (room: CollabRoom) =>
    Boolean(
      auth?.is_admin ||
        auth?.user?.role === 'admin' ||
        (auth?.user?.id && room.host_user_id === auth?.user?.id)
    );

  // Parallel multi-file drop into active room with progress bar
  const handleDropIntoRoom = async (e: React.ChangeEvent<HTMLInputElement>) => {
    if (!activeRoom || !e.target.files || e.target.files.length === 0) return;
    const selected = Array.from(e.target.files);
    setDropProgress(0);

    try {
      const CHUNK_SIZE = 4 * 1024 * 1024;
      const shareRes = await api.createShare({
        title: selected.length === 1 ? selected[0].name : `${selected[0].name} (+${selected.length - 1})`,
        mode: 'files',
        expires_seconds: 86400,
        meta: { encryption_mode: 'server-aes-gcm-compat' },
      });

      const tasks: { file: File; fileId: string; cIdx: number; start: number; end: number }[] = [];
      for (const file of selected) {
        const chunkCount = Math.ceil(file.size / CHUNK_SIZE) || 1;
        const regRes = await api.registerFile(
          shareRes.token,
          {
            name: file.name,
            relative_path: file.name,
            size: file.size,
            mime: file.type || 'application/octet-stream',
            chunk_size: CHUNK_SIZE,
            chunk_count: chunkCount,
          },
          shareRes.upload_token
        );
        for (let i = 0; i < chunkCount; i++) {
          tasks.push({
            file,
            fileId: regRes.file_id,
            cIdx: i,
            start: i * CHUNK_SIZE,
            end: Math.min((i + 1) * CHUNK_SIZE, file.size),
          });
        }
      }

      let cursor = 0;
      let completed = 0;
      const workerCount = Math.min(4, Math.max(1, tasks.length));

      await Promise.all(
        Array.from({ length: workerCount }, async () => {
          while (true) {
            const idx = cursor++;
            if (idx >= tasks.length) break;
            const t = tasks[idx];
            const buf = await t.file.slice(t.start, t.end).arrayBuffer();
            const sha = await sha256Hex(buf);
            const headers: Record<string, string> = {
              'x-upload-token': shareRes.upload_token,
              'Content-Type': 'application/octet-stream',
            };
            if (sha) headers['x-plaintext-sha256'] = sha;

            const putRes = await fetch(
              `/api/shares/${shareRes.token}/files/${t.fileId}/chunks/${t.cIdx}/plain`,
              { method: 'PUT', headers, body: buf }
            );
            if (!putRes.ok) throw new Error(`Chunk ${t.cIdx} upload failed`);
            completed++;
            setDropProgress(Math.round((completed / tasks.length) * 100));
          }
        })
      );

      const sender = auth?.user?.display_name || auth?.user?.username || 'LAN Peer';
      await api.addRoomItem(activeRoom.id, shareRes.token, sender, activeRoomPin);
    } catch (err: any) {
      alert(`Upload into room failed: ${err.message}`);
    } finally {
      setDropProgress(null);
      e.target.value = '';
    }
  };

  return (
    <div className="space-y-6">
      <div className="p-6 rounded-xl border border-surface-200 dark:border-surface-800 bg-white dark:bg-surface-900 space-y-4">
        <div className="flex items-center justify-between">
          <div>
            <h2 className="font-bold text-lg">Multi-Peer Live Rooms (Drop-Boxes)</h2>
            <p className="text-xs text-surface-500">
              Shared collaborative spaces where multiple LAN peers drop and retrieve files in real time.
            </p>
          </div>
          <div className="flex items-center gap-2">
            <button
              onClick={() => setShowCreateModal(true)}
              className="flex items-center gap-1.5 px-3 py-1.5 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white text-xs font-semibold shadow-sm"
            >
              <Plus size={14} /> New Room
            </button>
            <button
              onClick={fetchRooms}
              className="p-1.5 rounded-lg border border-surface-300 dark:border-surface-700 hover:bg-surface-100 dark:hover:bg-surface-800"
            >
              <RefreshCw size={14} className={loading ? 'animate-spin' : ''} />
            </button>
          </div>
        </div>

        {activeRoom ? (
          <div className="space-y-4 pt-4 border-t border-surface-200 dark:border-surface-800">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="flex items-center gap-2">
                <FolderOpen className="text-emerald-500" size={20} />
                <h3 className="font-bold text-base">{activeRoom.name}</h3>
                <span className="px-2 py-0.5 rounded text-[10px] font-mono bg-surface-100 dark:bg-surface-800 text-surface-500">
                  {activeRoom.items?.length || 0} payloads
                </span>
              </div>
              <div className="flex items-center gap-2">
                <label className="flex items-center gap-1.5 px-3 py-1.5 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white text-xs font-medium cursor-pointer shadow-sm">
                  <Upload size={13} /> Drop Files to Room
                  <input type="file" multiple onChange={handleDropIntoRoom} className="hidden" />
                </label>
                {canDeleteRoom(activeRoom) && (
                  <button
                    onClick={(e) => handleDeleteRoom(e, activeRoom.id)}
                    className="flex items-center gap-1 px-3 py-1.5 rounded-lg border border-red-500/30 text-red-500 hover:bg-red-500/10 text-xs font-medium"
                  >
                    <Trash2 size={13} /> Delete Room
                  </button>
                )}
                <button
                  onClick={() => {
                    setActiveRoom(null);
                    setActiveRoomPin(undefined);
                  }}
                  className="px-3 py-1.5 rounded-lg border border-surface-300 dark:border-surface-700 text-xs font-medium"
                >
                  Exit Room
                </button>
              </div>
            </div>

            {dropProgress !== null && (
              <div className="p-3 rounded-lg bg-emerald-500/10 border border-emerald-500/20 text-xs font-mono space-y-1.5">
                <div className="flex justify-between text-emerald-600 dark:text-emerald-400">
                  <span>Uploading to room (4x parallel)...</span>
                  <span>{dropProgress}%</span>
                </div>
                <div className="w-full h-1.5 rounded-full bg-surface-200 dark:bg-surface-800 overflow-hidden">
                  <div className="h-full bg-emerald-500 transition-all" style={{ width: `${dropProgress}%` }} />
                </div>
              </div>
            )}

            {activeRoom.items && activeRoom.items.length > 0 ? (
              <div className="grid grid-cols-1 md:grid-cols-2 gap-3">
                {activeRoom.items.map((item) => (
                  <div
                    key={item.id}
                    className="p-4 rounded-xl border border-surface-200 dark:border-surface-800 bg-surface-50 dark:bg-surface-950 flex items-center justify-between gap-3"
                  >
                    <div className="space-y-1 truncate">
                      <h4 className="font-bold text-xs truncate">{item.title || 'Shared File'}</h4>
                      <div className="flex items-center gap-2 text-[11px] text-surface-500 font-mono">
                        <span className="flex items-center gap-1">
                          <User size={11} /> {item.sender_name}
                        </span>
                        <span>•</span>
                        <span>PIN: {item.share_pin}</span>
                      </div>
                    </div>

                    <a
                      href={`/api/shares/${item.share_token}/zip`}
                      className="px-3 py-1.5 rounded-lg bg-surface-900 text-white dark:bg-surface-100 dark:text-surface-900 font-medium text-xs flex items-center gap-1 shadow-sm"
                    >
                      <Download size={13} /> Get
                    </a>
                  </div>
                ))}
              </div>
            ) : (
              <div className="py-12 border-2 border-dashed border-surface-200 dark:border-surface-800 rounded-xl text-center space-y-2">
                <Layers size={28} className="mx-auto text-surface-400" />
                <p className="text-sm font-medium">Room Drop-Box is Empty</p>
                <p className="text-xs text-surface-500">Drop files to share them instantly with everyone in this room.</p>
              </div>
            )}
          </div>
        ) : (
          <div className="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-3 gap-4">
            {rooms.map((room) => (
              <div
                key={room.id}
                onClick={() => handleOpenRoom(room)}
                className="p-5 rounded-xl border border-surface-200 dark:border-surface-800 bg-surface-50 dark:bg-surface-950 hover:border-emerald-500 cursor-pointer transition-all space-y-3"
              >
                <div className="flex items-center justify-between">
                  <h3 className="font-bold text-sm truncate">{room.name}</h3>
                  <div className="flex items-center gap-1.5">
                    {room.has_pin && (
                      <span className="p-1 rounded bg-amber-500/10 text-amber-600 dark:text-amber-400 border border-amber-500/20" title="PIN Protected">
                        <Lock size={12} />
                      </span>
                    )}
                    {canDeleteRoom(room) && (
                      <button
                        onClick={(e) => handleDeleteRoom(e, room.id)}
                        className="p-1 rounded text-surface-400 hover:text-red-500 hover:bg-red-500/10"
                        title="Delete Room"
                      >
                        <Trash2 size={12} />
                      </button>
                    )}
                  </div>
                </div>
                <div className="flex items-center justify-between text-xs text-surface-500 font-mono">
                  <span>{room.item_count || 0} payloads dropped</span>
                  <span className="text-emerald-600 dark:text-emerald-400 font-semibold">Enter →</span>
                </div>
              </div>
            ))}
          </div>
        )}
      </div>

      {showCreateModal && (
        <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/60 backdrop-blur-sm">
          <form
            onSubmit={handleCreateRoom}
            className="bg-white dark:bg-surface-900 border border-surface-200 dark:border-surface-800 rounded-2xl p-6 max-w-sm w-full space-y-4 shadow-2xl"
          >
            <h3 className="font-bold text-base">Host New Collaborative Room</h3>
            <div>
              <label className="block text-xs font-medium text-surface-600 dark:text-surface-400 mb-1">Room Name</label>
              <input
                type="text"
                required
                placeholder="e.g. Design Sync Room"
                value={newRoomName}
                onChange={(e) => setNewRoomName(e.target.value)}
                className="w-full px-3 py-1.5 text-xs rounded-lg border border-surface-300 dark:border-surface-700 bg-surface-50 dark:bg-surface-950"
              />
            </div>
            <div>
              <label className="block text-xs font-medium text-surface-600 dark:text-surface-400 mb-1">Room PIN (Optional)</label>
              <input
                type="text"
                placeholder="Leave blank for public room"
                value={newRoomPin}
                onChange={(e) => setNewRoomPin(e.target.value)}
                className="w-full px-3 py-1.5 text-xs rounded-lg border border-surface-300 dark:border-surface-700 bg-surface-50 dark:bg-surface-950"
              />
            </div>
            <div className="flex gap-2 pt-2">
              <button
                type="button"
                onClick={() => setShowCreateModal(false)}
                className="flex-1 py-2 rounded-lg border border-surface-300 dark:border-surface-700 text-xs font-medium"
              >
                Cancel
              </button>
              <button
                type="submit"
                className="flex-1 py-2 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white font-semibold text-xs"
              >
                Create Room
              </button>
            </div>
          </form>
        </div>
      )}
    </div>
  );
};
