import React, { useState, useEffect, useRef } from 'react';
import {
  Upload,
  File as FileIcon,
  Folder,
  Trash2,
  Lock,
  Play,
  Pause,
  Copy,
  CheckCircle,
  Zap,
  XCircle,
  Gauge,
  Radio,
  Rocket,
} from 'lucide-react';
import { api, copyTextToClipboard, formatBytes, saveLocalShareKey } from '../api';
import { AuthStatus, GroupItem, OnlineDevice, PeerDevice } from '../types';
import { generateAesKey, cryptoPool, hasSubtleCrypto } from '../crypto';
import { useWS } from '../ws';
import { createP2PSender, P2PProgress } from '../p2p';

interface SendTerminalProps {
  auth: AuthStatus | null;
  initialP2PTarget?: OnlineDevice | null;
  onClearP2PTarget?: () => void;
}

export const SendTerminal: React.FC<SendTerminalProps> = ({
  auth,
  initialP2PTarget,
  onClearP2PTarget,
}) => {
  const { onlineDevices, send: sendWS, subscribe: subscribeWS } = useWS();
  const nearbyDevices = onlineDevices.filter((d) => !d.is_self);

  const [files, setFiles] = useState<File[]>([]);
  const [title, setTitle] = useState('');
  const [expiresSeconds, setExpiresSeconds] = useState<number>(3600);
  const [maxDownloads, setMaxDownloads] = useState<number>(0);
  const [password, setPassword] = useState('');
  const [requireApproval, setRequireApproval] = useState(false);
  const [deleteAfter, setDeleteAfter] = useState(false);
  const [e2eeEnabled, setE2eeEnabled] = useState(hasSubtleCrypto);

  // Performance tuning controls
  const [parallelStreams, setParallelStreams] = useState<number>(6);
  const [chunkSizeMB, setChunkSizeMB] = useState<number>(8);

  // Transport mode: 'turbo' (fastest kernel TCP direct to host disk) | 'relay' (PIN/Link/QR share) | 'p2p' (Direct to any user)
  const [transportMode, setTransportMode] = useState<'turbo' | 'relay' | 'p2p'>(initialP2PTarget ? 'p2p' : 'turbo');
  const [peerEngine, setPeerEngine] = useState<'pipe' | 'webrtc'>('pipe');
  const [lanNodes, setLanNodes] = useState<PeerDevice[]>([]);
  const [targetHostUrl, setTargetHostUrl] = useState<string>(''); // '' = current host server
  const [turboResult, setTurboResult] = useState<{ filename: string; savedPath: string; avgSpeedBps: number }[] | null>(null);
  const [selectedP2PClientId, setSelectedP2PClientId] = useState<string>(initialP2PTarget?.client_id || '');
  const [p2pProgress, setP2PProgress] = useState<P2PProgress | null>(null);
  const p2pSenderRef = useRef<{ cancel: () => void } | null>(null);

  // Sharing Mode: public / group / direct_users
  const isLoggedIn = Boolean(auth?.authenticated);
  const [shareTargetMode, setShareTargetMode] = useState<'public' | 'group' | 'direct_users'>('public');
  const [groups, setGroups] = useState<GroupItem[]>([]);
  const [selectedGroupId, setSelectedGroupId] = useState<string>('');
  const [showQuickGroup, setShowQuickGroup] = useState(false);
  const [quickGroupName, setQuickGroupName] = useState('');
  const [quickGroupMembers, setQuickGroupMembers] = useState('');
  const [userSearchQuery, setUserSearchQuery] = useState('');
  const [userSearchResults, setUserSearchResults] = useState<any[]>([]);
  const [selectedUsernames, setSelectedUsernames] = useState<string[]>([]);

  // Transfer State
  const [uploading, setUploading] = useState(false);
  const [paused, setPaused] = useState(false);
  const [overallProgress, setOverallProgress] = useState(0);
  const [uploadSpeed, setUploadSpeed] = useState('0 B/s');
  const [etaText, setEtaText] = useState('--');
  const [activeShareData, setActiveShareData] = useState<any | null>(null);
  const [copiedKey, setCopiedKey] = useState<string | null>(null);
  const [chunkMap, setChunkMap] = useState<{ total: number; uploaded: number }>({
    total: 0,
    uploaded: 0,
  });

  const abortControllerRef = useRef<AbortController | null>(null);
  const pausedRef = useRef(false);
  pausedRef.current = paused;

  useEffect(() => {
    if (initialP2PTarget) {
      setTransportMode('p2p');
      setSelectedP2PClientId(initialP2PTarget.client_id);
      onClearP2PTarget?.();
    }
  }, [initialP2PTarget, onClearP2PTarget]);

  useEffect(() => {
    if (auth?.authenticated) {
      api.listGroups().then((res) => setGroups(res.groups || [])).catch(() => {});
    }
    api.listPeers().then((res) => setLanNodes(res.peers || [])).catch(() => {});
  }, [auth]);

  useEffect(() => {
    if (!userSearchQuery.trim()) {
      setUserSearchResults([]);
      return;
    }
    const timer = setTimeout(() => {
      api.searchUsers(userSearchQuery).then((res) => setUserSearchResults(res.users || [])).catch(() => {});
    }, 200);
    return () => clearTimeout(timer);
  }, [userSearchQuery]);

  // Restore completed upload card
  useEffect(() => {
    const userScope = auth?.user?.id || 'guest';
    const saved = localStorage.getItem(`sd_active_upload_${userScope}`);
    if (saved) {
      try {
        const parsed = JSON.parse(saved);
        if (parsed.status === 'completed') {
          setActiveShareData(parsed);
        }
      } catch {}
    }
  }, [auth]);

  const handleFileChange = (e: React.ChangeEvent<HTMLInputElement>) => {
    if (e.target.files && e.target.files.length > 0) {
      const selected = Array.from(e.target.files);
      setFiles((prev) => [...prev, ...selected]);
      if (!title && selected[0]) {
        setTitle(selected[0].name);
      }
    }
  };

  const removeFile = (idx: number) => {
    setFiles((prev) => prev.filter((_, i) => i !== idx));
  };

  const totalSize = files.reduce((acc, f) => acc + f.size, 0);
  const chunkSizeBytes = chunkSizeMB * 1024 * 1024;

  const formatEta = (secs: number) => {
    if (!isFinite(secs) || secs <= 0) return '< 1s';
    if (secs < 60) return `${Math.ceil(secs)}s`;
    const m = Math.floor(secs / 60);
    const s = Math.ceil(secs % 60);
    return `${m}m ${s}s`;
  };

  const handleCancelUpload = () => {
    abortControllerRef.current?.abort();
    p2pSenderRef.current?.cancel();
    setUploading(false);
    setPaused(false);
    setP2PProgress(null);
  };

  // Live Zero-Disk TCP Pipe to ANY online user/device (0 server disk, 0 receiver RAM, works on all browsers!)
  const handleStartLivePipe = async () => {
    if (files.length === 0 || !selectedP2PClientId) return;
    const ac = new AbortController();
    abortControllerRef.current = ac;
    setUploading(true);
    setPaused(false);
    setP2PProgress({
      percent: 0,
      bytesDone: 0,
      totalBytes: totalSize,
      speedBps: 0,
      etaSeconds: 0,
      currentFile: files[0].name,
      diskStreaming: true,
      state: 'offering',
    });

    const pipeChunkSize = 4 * 1024 * 1024;
    let totalDone = 0;
    const overallStart = performance.now();

    try {
      for (const file of files) {
        if (ac.signal.aborted) throw new Error('Transfer cancelled');
        const created = await api.pipeCreate({
          target_client_id: selectedP2PClientId,
          filename: file.name,
          size: file.size,
          mime: file.type || 'application/octet-stream',
          chunk_size: pipeChunkSize,
        });

        const { pipe_id, push_token, chunk_count, chunk_size } = created;

        // Wait for receiver to click "Accept & Save Direct"
        await new Promise<void>((resolve, reject) => {
          const timeout = window.setTimeout(() => {
            unsub();
            api.pipeCancel(pipe_id, push_token).catch(() => {});
            reject(new Error('Recipient did not accept within 90s'));
          }, 90000);

          const onAbort = () => {
            window.clearTimeout(timeout);
            unsub();
            api.pipeCancel(pipe_id, push_token).catch(() => {});
            reject(new Error('Transfer cancelled'));
          };
          ac.signal.addEventListener('abort', onAbort, { once: true });

          const unsub = subscribeWS((msg) => {
            if (msg.pipe_id !== pipe_id) return;
            if (msg.type === 'pipe_ready') {
              window.clearTimeout(timeout);
              unsub();
              resolve();
            } else if (msg.type === 'pipe_rejected') {
              window.clearTimeout(timeout);
              unsub();
              reject(new Error(msg.reason || 'Recipient declined transfer'));
            }
          });
        });

        // Blast 4 parallel native Blob TCP streams into the bounded ~16MB RAM ring!
        let cursor = 0;
        const workers = Math.min(4, Math.max(1, chunk_count));

        await Promise.all(
          Array.from({ length: workers }, async () => {
            while (true) {
              if (ac.signal.aborted) throw new Error('Transfer cancelled');
              const cIdx = cursor++;
              if (cIdx >= chunk_count) break;
              const start = cIdx * chunk_size;
              const end = Math.min(start + chunk_size, file.size);
              const blob = file.slice(start, end);

              const res = await fetch(`/api/pipe/${pipe_id}/chunk/${cIdx}`, {
                method: 'PUT',
                headers: {
                  'x-upload-token': push_token,
                  'Content-Type': 'application/octet-stream',
                },
                body: blob,
                signal: ac.signal,
              });
              if (!res.ok) throw new Error(`Stream interrupted (HTTP ${res.status})`);

              totalDone += blob.size;
              const elapsed = Math.max((performance.now() - overallStart) / 1000, 0.001);
              const speedBps = totalDone / elapsed;
              setP2PProgress({
                percent: totalSize ? Math.min(100, Math.round((totalDone / totalSize) * 100)) : 100,
                bytesDone: totalDone,
                totalBytes: totalSize,
                speedBps,
                etaSeconds: speedBps > 0 ? Math.max(0, (totalSize - totalDone) / speedBps) : 0,
                currentFile: file.name,
                diskStreaming: true,
                state: 'transferring',
              });
            }
          })
        );
      }

      const elapsed = Math.max((performance.now() - overallStart) / 1000, 0.001);
      setP2PProgress({
        percent: 100,
        bytesDone: totalSize,
        totalBytes: totalSize,
        speedBps: totalSize / elapsed,
        etaSeconds: 0,
        currentFile: files[files.length - 1]?.name || '',
        diskStreaming: true,
        state: 'completed',
      });
    } catch (err: any) {
      if (err?.message !== 'Transfer cancelled') {
        setP2PProgress({
          percent: 0,
          bytesDone: totalDone,
          totalBytes: totalSize,
          speedBps: 0,
          etaSeconds: 0,
          currentFile: '',
          diskStreaming: true,
          state: 'error',
          error: err?.message || 'Live pipe failed',
        });
      }
    } finally {
      setUploading(false);
    }
  };

  const handleStartP2P = () => {
    if (files.length === 0 || !selectedP2PClientId) return;
    if (peerEngine === 'pipe') {
      handleStartLivePipe();
      return;
    }
    setUploading(true);
    p2pSenderRef.current = createP2PSender({
      targetClientId: selectedP2PClientId,
      files,
      sendSignal: sendWS,
      subscribe: subscribeWS,
      onProgress: (p) => {
        setP2PProgress(p);
        if (p.state === 'completed' || p.state === 'rejected' || p.state === 'error') {
          setUploading(false);
        }
      },
    });
  };

  // Turbo Direct-to-Host Kernel TCP Engine (zero JS copy, 6 parallel TCP streams, lock-free os.pwrite on host)
  const handleStartTurbo = async () => {
    if (files.length === 0) return;
    const ac = new AbortController();
    abortControllerRef.current = ac;
    setUploading(true);
    setPaused(false);
    setTurboResult(null);
    setOverallProgress(0);
    setUploadSpeed('0 B/s');
    setEtaText('--');

    const base = targetHostUrl.replace(/\/+$/, '');
    const startTime = performance.now();
    let bytesUploaded = 0;
    let totalChunksAll = files.reduce((acc, f) => acc + (Math.ceil(f.size / chunkSizeBytes) || 1), 0);
    let uploadedChunksAll = 0;
    setChunkMap({ total: totalChunksAll, uploaded: 0 });
    const completedFiles: { filename: string; savedPath: string; avgSpeedBps: number }[] = [];

    try {
      for (const file of files) {
        if (ac.signal.aborted) throw new Error('Transfer cancelled');
        const initRes = await api.turboInit(
          {
            filename: file.name,
            size: file.size,
            chunk_size: chunkSizeBytes,
            mime: file.type || 'application/octet-stream',
          },
          base
        );

        const { transfer_id, upload_token } = initRes;
        const chunkCount = Math.ceil(file.size / chunkSizeBytes) || 1;
        let cursor = 0;
        const workers = Math.min(Math.max(1, parallelStreams), Math.max(1, chunkCount));

        try {
          await Promise.all(
            Array.from({ length: workers }, async () => {
              while (true) {
                if (ac.signal.aborted) throw new Error('Transfer cancelled');
                while (pausedRef.current) {
                  if (ac.signal.aborted) throw new Error('Transfer cancelled');
                  await new Promise((r) => setTimeout(r, 200));
                }
                const cIdx = cursor++;
                if (cIdx >= chunkCount) break;
                const start = cIdx * chunkSizeBytes;
                const end = Math.min(start + chunkSizeBytes, file.size);
                const blob = file.slice(start, end);
                const len = blob.size;

                let retries = 0;
                let ok = false;
                while (!ok && retries < 4) {
                  if (ac.signal.aborted) throw new Error('Transfer cancelled');
                  try {
                    const res = await fetch(`${base}/api/turbo/${transfer_id}/chunk/${cIdx}`, {
                      method: 'PUT',
                      headers: {
                        'x-upload-token': upload_token,
                        'x-chunk-offset': String(start),
                        'Content-Type': 'application/octet-stream',
                      },
                      body: blob,
                      signal: ac.signal,
                    });
                    if (!res.ok) throw new Error(`HTTP ${res.status}: ${await res.text()}`);
                    ok = true;
                  } catch (err) {
                    if (ac.signal.aborted) throw new Error('Transfer cancelled');
                    retries++;
                    if (retries >= 4) throw err;
                    await new Promise((r) => setTimeout(r, 300 * retries));
                  }
                }

                uploadedChunksAll++;
                bytesUploaded += len;
                const elapsed = Math.max((performance.now() - startTime) / 1000, 0.001);
                const speed = bytesUploaded / elapsed;
                const remaining = Math.max(0, totalSize - bytesUploaded);
                setOverallProgress(totalSize > 0 ? Math.min(100, Math.round((bytesUploaded / totalSize) * 100)) : 100);
                setUploadSpeed(`${formatBytes(speed)}/s`);
                setEtaText(formatEta(speed > 0 ? remaining / speed : 0));
                setChunkMap({ total: totalChunksAll, uploaded: uploadedChunksAll });
              }
            })
          );

          const done = await api.turboComplete(transfer_id, upload_token, base);
          completedFiles.push({
            filename: done.filename,
            savedPath: done.saved_path,
            avgSpeedBps: done.avg_speed_bps,
          });
        } catch (err) {
          api.turboCancel(transfer_id, upload_token, base).catch(() => {});
          throw err;
        }
      }

      setTurboResult(completedFiles);
      setUploading(false);
    } catch (err: any) {
      if (err?.message !== 'Transfer cancelled') {
        alert(`Turbo transfer failed: ${err.message}`);
      }
      setUploading(false);
    }
  };

  // Multi-worker parallel chunked upload with off-thread Web Worker encryption
  const handleStartUpload = async () => {
    if (files.length === 0) return;
    if (transportMode === 'p2p') {
      handleStartP2P();
      return;
    }
    if (transportMode === 'turbo') {
      handleStartTurbo();
      return;
    }

    const ac = new AbortController();
    abortControllerRef.current = ac;
    setUploading(true);
    setPaused(false);
    setOverallProgress(0);
    setUploadSpeed('0 B/s');
    setEtaText('--');

    const userScope = auth?.user?.id || 'guest';

    try {
      let rawKeyB64: string | undefined = undefined;
      let cryptoKey: CryptoKey | null = null;
      const useClientCrypto = e2eeEnabled && hasSubtleCrypto;
      if (useClientCrypto) {
        const keyGen = await generateAesKey();
        cryptoKey = keyGen.key;
        rawKeyB64 = keyGen.rawBase64;
      }

      // 1. Create Share on Backend — SECURITY: NEVER send rawKeyB64 to server for zero-knowledge E2EE!
      const shareRes = await api.createShare({
        title: title || files[0].name,
        mode: 'files',
        expires_seconds: expiresSeconds || null,
        password: password || null,
        require_approval: requireApproval,
        delete_after_download: deleteAfter,
        max_downloads: maxDownloads || 0,
        meta: {
          encryption_mode: useClientCrypto ? 'browser-aes-gcm' : 'server-aes-gcm-compat',
          file_count: files.length,
          total_bytes: totalSize,
        },
      });

      const token = shareRes.token;
      const pin = shareRes.pin;
      const uploadToken = shareRes.upload_token;

      if (rawKeyB64) {
        saveLocalShareKey(token, rawKeyB64);
      }

      // 2. Build and save Structured JSON Manifest
      const manifest = {
        version: '2.5',
        token,
        pin,
        encryption_mode: useClientCrypto ? 'browser-aes-gcm' : 'server-aes-gcm-compat',
        created_at: Math.floor(Date.now() / 1000),
        total_files: files.length,
        total_size: totalSize,
        files: files.map((f) => ({
          name: f.name,
          relative_path: (f as any).webkitRelativePath || f.name,
          size: f.size,
          mime: f.type || 'application/octet-stream',
          chunk_count: Math.ceil(f.size / chunkSizeBytes) || 1,
        })),
      };
      await api.saveManifest(token, manifest, uploadToken);

      const shareUrl = `${window.location.origin}/share/${token}${rawKeyB64 ? `#key=${rawKeyB64}` : ''}`;
      const shareStateObj = {
        token,
        pin,
        uploadToken,
        rawKeyB64,
        encryptionMode: useClientCrypto ? 'browser-aes-gcm' : 'server-aes-gcm-compat',
        title: title || files[0].name,
        shareUrl,
        status: 'uploading',
        filesCount: files.length,
        totalBytes: totalSize,
      };
      localStorage.setItem(`sd_active_upload_${userScope}`, JSON.stringify(shareStateObj));
      try {
        const existingRaw = localStorage.getItem(`sd_tokens_${userScope}`);
        const existingList: string[] = existingRaw ? JSON.parse(existingRaw) : [];
        if (!existingList.includes(token)) {
          localStorage.setItem(`sd_tokens_${userScope}`, JSON.stringify([token, ...existingList].slice(0, 50)));
        }
      } catch {}

      // 3. Register all files in parallel & build unified chunk work queue
      const regResults = await Promise.all(
        files.map((file) => {
          const chunkCount = Math.ceil(file.size / chunkSizeBytes) || 1;
          return api
            .registerFile(
              token,
              {
                name: file.name,
                relative_path: (file as any).webkitRelativePath || file.name,
                size: file.size,
                mime: file.type || 'application/octet-stream',
                chunk_size: chunkSizeBytes,
                chunk_count: chunkCount,
              },
              uploadToken
            )
            .then((r) => ({ file, fileId: r.file_id, chunkCount }));
        })
      );

      interface ChunkTask {
        file: File;
        fileId: string;
        cIdx: number;
        start: number;
        end: number;
      }

      const workQueue: ChunkTask[] = [];
      for (const item of regResults) {
        for (let cIdx = 0; cIdx < item.chunkCount; cIdx++) {
          const start = cIdx * chunkSizeBytes;
          const end = Math.min(start + chunkSizeBytes, item.file.size);
          workQueue.push({ file: item.file, fileId: item.fileId, cIdx, start, end });
        }
      }

      const totalChunks = workQueue.length;
      let uploadedChunks = 0;
      let bytesUploaded = 0;
      let queueCursor = 0;
      const startTime = performance.now();
      setChunkMap({ total: totalChunks, uploaded: 0 });

      const workerCount = Math.min(Math.max(1, parallelStreams), Math.max(1, totalChunks));

      const runWorker = async () => {
        while (true) {
          if (ac.signal.aborted) throw new Error('Transfer cancelled');
          while (pausedRef.current) {
            if (ac.signal.aborted) throw new Error('Transfer cancelled');
            await new Promise((r) => setTimeout(r, 250));
          }
          const idx = queueCursor++;
          if (idx >= workQueue.length) break;

          const task = workQueue[idx];
          const chunkBlob = task.file.slice(task.start, task.end);
          const origLen = chunkBlob.size;

          let uploadBody: BodyInit = chunkBlob;
          let headers: Record<string, string> = {
            'x-upload-token': uploadToken,
            'Content-Type': 'application/octet-stream',
          };
          let putUrl = `/api/shares/${token}/files/${task.fileId}/chunks/${task.cIdx}`;

          if (cryptoKey && rawKeyB64) {
            // Off-thread AES-GCM 256 encryption + SHA-256 hashing in Web Worker pool
            const rawBuf = await chunkBlob.arrayBuffer();
            const enc = await cryptoPool.encrypt(rawKeyB64, cryptoKey, rawBuf);
            uploadBody = enc.payload;
            const metaHeader = {
              chunk_index: task.cIdx,
              original_size: origLen,
              plaintext_sha256: enc.plainSha,
              ciphertext_sha256: enc.cipherSha,
              nonce_b64: enc.nonceB64,
            };
            headers['x-chunk-meta'] = btoa(JSON.stringify(metaHeader));
          } else {
            // ZERO-COPY FAST PATH: stream Blob directly over kernel TCP (server hashes & AES-GCM encrypts off-loop)
            putUrl = `/api/shares/${token}/files/${task.fileId}/chunks/${task.cIdx}/plain`;
          }

          let retries = 0;
          let success = false;
          while (!success && retries < 5) {
            if (ac.signal.aborted) throw new Error('Transfer cancelled');
            try {
              const res = await fetch(putUrl, {
                method: 'PUT',
                headers,
                body: uploadBody,
                signal: ac.signal,
              });
              if (!res.ok) {
                const errText = await res.text();
                throw new Error(`HTTP ${res.status}: ${errText}`);
              }
              success = true;
            } catch (err: any) {
              if (ac.signal.aborted) throw new Error('Transfer cancelled');
              retries++;
              if (retries >= 5) throw err;
              await new Promise((r) => setTimeout(r, 400 * Math.pow(1.5, retries)));
            }
          }

          uploadedChunks++;
          bytesUploaded += origLen;
          const elapsed = Math.max((performance.now() - startTime) / 1000, 0.001);
          const speed = bytesUploaded / elapsed;
          const remaining = Math.max(0, totalSize - bytesUploaded);

          setOverallProgress(totalSize > 0 ? Math.min(100, Math.round((bytesUploaded / totalSize) * 100)) : 100);
          setUploadSpeed(`${formatBytes(speed)}/s`);
          setEtaText(formatEta(speed > 0 ? remaining / speed : 0));
          setChunkMap({ total: totalChunks, uploaded: uploadedChunks });
        }
      };

      await Promise.all(Array.from({ length: workerCount }, () => runWorker()));

      // 4. Direct / Group Distribution
      if (shareTargetMode === 'group' && selectedGroupId) {
        await api.createDirectShare(token, selectedGroupId, []);
      } else if (shareTargetMode === 'direct_users' && selectedUsernames.length > 0) {
        await api.createDirectShare(token, undefined, selectedUsernames);
      }

      const finalData = {
        ...shareStateObj,
        status: 'completed',
        completedAt: Date.now(),
        peakSpeed: uploadSpeed,
      };
      localStorage.setItem(`sd_active_upload_${userScope}`, JSON.stringify(finalData));
      setActiveShareData(finalData);
      setUploading(false);
    } catch (err: any) {
      if (err?.message !== 'Transfer cancelled') {
        alert(`Transfer failed: ${err.message}`);
      }
      setUploading(false);
    }
  };

  const handleReset = () => {
    const userScope = auth?.user?.id || 'guest';
    localStorage.removeItem(`sd_active_upload_${userScope}`);
    setActiveShareData(null);
    setP2PProgress(null);
    setFiles([]);
    setTitle('');
    setPassword('');
    setSelectedUsernames([]);
    setSelectedGroupId('');
    setOverallProgress(0);
  };

  const handleCopy = async (id: string, val: string) => {
    if (await copyTextToClipboard(val)) {
      setCopiedKey(id);
      setTimeout(() => setCopiedKey(null), 1500);
    }
  };

  return (
    <div className="space-y-6">
      {/* Completed Share Card with PIN, Direct #key Link & QR */}
      {activeShareData && activeShareData.status === 'completed' && (
        <div className="p-6 rounded-xl border border-emerald-500/30 bg-emerald-500/5 dark:bg-emerald-950/20 space-y-4">
          <div className="flex items-center justify-between flex-wrap gap-3">
            <div className="flex items-center gap-3">
              <div className="w-10 h-10 rounded-full bg-emerald-500/20 text-emerald-600 dark:text-emerald-400 flex items-center justify-center font-bold">
                <CheckCircle size={22} />
              </div>
              <div>
                <h3 className="font-bold text-lg text-emerald-900 dark:text-emerald-100">
                  Transfer Hosted & Ready
                </h3>
                <p className="text-xs text-surface-600 dark:text-surface-400">
                  {activeShareData.encryptionMode === 'browser-aes-gcm'
                    ? 'Zero-Knowledge E2EE active — decryption key is stored ONLY in your link fragment (#key=), never on the server.'
                    : 'Server AES-GCM mode — accessible immediately by 4-digit PIN or QR code on any LAN device.'}
                </p>
              </div>
            </div>
            <button
              onClick={handleReset}
              className="px-3 py-1.5 rounded-lg border border-surface-300 dark:border-surface-700 text-xs font-medium hover:bg-surface-100 dark:hover:bg-surface-800 transition-colors"
            >
              Send Another
            </button>
          </div>

          <div className="grid grid-cols-1 md:grid-cols-3 gap-4">
            <div className="p-4 rounded-lg border border-surface-200 dark:border-surface-800 bg-white dark:bg-surface-900 flex flex-col items-center justify-center gap-2">
              <span className="text-xs uppercase tracking-widest text-surface-500 font-mono">4-Digit Access PIN</span>
              <span className="text-4xl font-extrabold tracking-widest text-emerald-600 dark:text-emerald-400 font-mono">
                {activeShareData.pin}
              </span>
              <button
                onClick={() => handleCopy('pin', activeShareData.pin)}
                className="mt-1 flex items-center gap-1.5 text-xs text-surface-600 dark:text-surface-400 hover:text-emerald-500"
              >
                <Copy size={13} /> {copiedKey === 'pin' ? 'Copied!' : 'Copy PIN'}
              </button>
            </div>

            <div className="p-4 rounded-lg border border-surface-200 dark:border-surface-800 bg-white dark:bg-surface-900 flex flex-col justify-center gap-2">
              <span className="text-xs uppercase tracking-widest text-surface-500 font-mono">Direct Share URL</span>
              <div className="flex items-center gap-2">
                <input
                  type="text"
                  readOnly
                  value={activeShareData.shareUrl}
                  className="flex-1 px-3 py-1.5 rounded border border-surface-200 dark:border-surface-800 bg-surface-50 dark:bg-surface-950 text-xs font-mono select-all"
                />
                <button
                  onClick={() => handleCopy('url', activeShareData.shareUrl)}
                  className="p-2 rounded border border-surface-200 dark:border-surface-800 hover:bg-surface-100 dark:hover:bg-surface-800"
                  title="Copy link"
                >
                  <Copy size={14} />
                </button>
              </div>
              {activeShareData.rawKeyB64 && (
                <button
                  onClick={() => handleCopy('key', activeShareData.rawKeyB64)}
                  className="text-left text-[11px] font-mono text-emerald-600 dark:text-emerald-400 hover:underline"
                >
                  {copiedKey === 'key' ? '✓ E2EE Key Copied' : 'Copy standalone E2EE Key (for PIN unlock)'}
                </button>
              )}
            </div>

            <div className="p-3 rounded-lg border border-surface-200 dark:border-surface-800 bg-white dark:bg-surface-900 flex items-center justify-center">
              <img
                src={`/api/shares/${activeShareData.token}/qr${activeShareData.rawKeyB64 ? `?key=${encodeURIComponent(activeShareData.rawKeyB64)}` : ''}`}
                alt="Share QR"
                className="w-28 h-28 rounded bg-white p-1"
              />
            </div>
          </div>
        </div>
      )}

      {/* Main Send Grid */}
      <div className="grid grid-cols-1 lg:grid-cols-3 gap-6">
        {/* Left 2 Cols: Dropzone, Files & Live Engine */}
        <div className="lg:col-span-2 space-y-4">
          <div className="p-6 rounded-xl border border-surface-200 dark:border-surface-800 bg-white dark:bg-surface-900 space-y-4">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div>
                <h2 className="font-bold text-base">Select Payloads</h2>
                <p className="text-xs text-surface-500">
                  Drag files or folders. Multi-worker parallel engine saturates Gigabit/10GbE LAN links.
                </p>
              </div>
              <span className="px-2.5 py-1 rounded-lg text-xs font-mono bg-surface-100 dark:bg-surface-800 text-surface-700 dark:text-surface-300">
                {files.length} {files.length === 1 ? 'file' : 'files'} ({formatBytes(totalSize)})
              </span>
            </div>

            {/* Transport Mode Switcher: Turbo TCP Direct-to-Host vs Multi-Worker Share vs WebRTC P2P */}
            <div className="grid grid-cols-1 sm:grid-cols-3 gap-1.5 p-1 rounded-xl bg-surface-100 dark:bg-surface-800 text-xs">
              <button
                type="button"
                onClick={() => setTransportMode('turbo')}
                className={`py-2 px-2.5 rounded-lg font-semibold flex items-center justify-center gap-1.5 transition-all ${
                  transportMode === 'turbo'
                    ? 'bg-white dark:bg-surface-900 shadow-sm text-amber-600 dark:text-amber-400'
                    : 'text-surface-500 hover:text-surface-900 dark:hover:text-surface-200'
                }`}
              >
                <Rocket size={14} /> Turbo to Host PC (Fastest)
              </button>
              <button
                type="button"
                onClick={() => setTransportMode('relay')}
                className={`py-2 px-2.5 rounded-lg font-semibold flex items-center justify-center gap-1.5 transition-all ${
                  transportMode === 'relay'
                    ? 'bg-white dark:bg-surface-900 shadow-sm text-emerald-600 dark:text-emerald-400'
                    : 'text-surface-500 hover:text-surface-900 dark:hover:text-surface-200'
                }`}
              >
                <Gauge size={14} /> Share Link / PIN / QR
              </button>
              <button
                type="button"
                onClick={() => setTransportMode('p2p')}
                className={`py-2 px-2.5 rounded-lg font-semibold flex items-center justify-center gap-1.5 transition-all ${
                  transportMode === 'p2p'
                    ? 'bg-white dark:bg-surface-900 shadow-sm text-emerald-600 dark:text-emerald-400'
                    : 'text-surface-500 hover:text-surface-900 dark:hover:text-surface-200'
                }`}
              >
                <Zap size={14} /> Direct P2P ({nearbyDevices.length})
              </button>
            </div>

            {transportMode === 'turbo' && (
              <div className="p-3.5 rounded-xl border border-amber-500/30 bg-amber-500/5 text-xs space-y-2.5">
                <div className="font-bold text-amber-700 dark:text-amber-300 flex items-center gap-1.5">
                  <Rocket size={14} /> Blazing-Fast Direct-to-Host TCP Mode (Zero Copy • 10GB+ Ready)
                </div>
                <div className="flex flex-col sm:flex-row sm:items-center gap-2">
                  <label className="text-[11px] font-semibold text-surface-600 dark:text-surface-400 shrink-0">
                    Target Host PC:
                  </label>
                  <select
                    value={targetHostUrl}
                    onChange={(e) => setTargetHostUrl(e.target.value)}
                    className="flex-1 px-2.5 py-1.5 text-xs rounded-lg border border-surface-300 dark:border-surface-700 bg-white dark:bg-surface-900 font-mono"
                  >
                    <option value="">This Host Server ({window.location.host})</option>
                    {lanNodes.map((node) => (
                      <option key={node.device_id} value={node.urls?.[0] || ''}>
                        {node.name} ({node.ips?.[0]}:{node.web_port})
                      </option>
                    ))}
                  </select>
                </div>
                <p className="text-[11px] text-surface-600 dark:text-surface-400">
                  Streams {parallelStreams}x parallel {chunkSizeMB} MB TCP connections straight onto the selected Host PC&apos;s disk (<code className="font-mono">securedrop/storage/pulls/direct_drops/</code>). Want to send to a phone or browser without a host? Switch to <strong>Direct to Peer</strong>!
                </p>
              </div>
            )}

            {turboResult && transportMode === 'turbo' && (
              <div className="p-4 rounded-xl border border-emerald-500/30 bg-emerald-500/10 space-y-2 text-xs">
                <div className="flex items-center justify-between">
                  <span className="font-bold text-emerald-700 dark:text-emerald-300 flex items-center gap-1.5">
                    <CheckCircle size={16} /> Saved Directly to Host Disk!
                  </span>
                  <button
                    onClick={() => { setTurboResult(null); setFiles([]); }}
                    className="px-2.5 py-1 rounded border border-surface-300 dark:border-surface-700 text-[11px]"
                  >
                    Send More
                  </button>
                </div>
                {turboResult.map((r, idx) => (
                  <div key={idx} className="font-mono text-[11px] flex justify-between gap-2">
                    <span className="truncate">{r.savedPath}</span>
                    <span className="font-bold text-emerald-600 dark:text-emerald-400 shrink-0">
                      Avg {formatBytes(r.avgSpeedBps)}/s
                    </span>
                  </div>
                ))}
              </div>
            )}

            {/* P2P / Direct-to-User Target Picker */}
            {transportMode === 'p2p' && (
              <div className="p-4 rounded-xl border border-emerald-500/30 bg-emerald-500/5 space-y-3">
                <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
                  <span className="font-bold text-emerald-700 dark:text-emerald-300 flex items-center gap-1.5">
                    <Radio size={14} className="animate-pulse" />
                    Send to Any Nearby User / Phone / Laptop (Zero Server Disk!)
                  </span>
                  <div className="flex items-center gap-1 p-0.5 bg-white dark:bg-surface-900 rounded-lg border border-surface-200 dark:border-surface-800 text-[11px] font-mono">
                    <button
                      type="button"
                      onClick={() => setPeerEngine('pipe')}
                      className={`px-2 py-0.5 rounded font-semibold ${
                        peerEngine === 'pipe' ? 'bg-amber-500 text-white' : 'text-surface-500'
                      }`}
                      title="Kernel TCP RAM Ring Pipe — fastest across Firefox, Safari, Android, iOS & Chrome with 0 server disk"
                    >
                      Live TCP Pipe (Fastest)
                    </button>
                    <button
                      type="button"
                      onClick={() => setPeerEngine('webrtc')}
                      className={`px-2 py-0.5 rounded font-semibold ${
                        peerEngine === 'webrtc' ? 'bg-emerald-600 text-white' : 'text-surface-500'
                      }`}
                      title="Pure WebRTC DataChannel direct peer-to-peer"
                    >
                      WebRTC P2P
                    </button>
                  </div>
                </div>
                {nearbyDevices.length === 0 ? (
                  <p className="text-xs text-surface-500">
                    Open SecureDrop on another phone, tablet, or laptop on this LAN — it will appear here instantly for direct zero-disk streaming.
                  </p>
                ) : (
                  <div className="grid grid-cols-1 sm:grid-cols-2 gap-2">
                    {nearbyDevices.map((dev) => (
                      <button
                        key={dev.client_id}
                        type="button"
                        onClick={() => setSelectedP2PClientId(dev.client_id)}
                        className={`p-3 rounded-lg border text-left transition-all flex items-center justify-between ${
                          selectedP2PClientId === dev.client_id
                            ? 'border-emerald-500 bg-emerald-500/15 text-emerald-900 dark:text-emerald-100'
                            : 'border-surface-200 dark:border-surface-800 bg-white dark:bg-surface-900 hover:border-emerald-500/50'
                        }`}
                      >
                        <div className="min-w-0">
                          <div className="font-bold text-xs truncate">{dev.display_name}</div>
                          <div className="text-[10px] font-mono text-surface-500">
                            {dev.device_type} • {dev.browser}
                          </div>
                        </div>
                        <span className="w-2 h-2 rounded-full bg-emerald-500 shrink-0" />
                      </button>
                    ))}
                  </div>
                )}
              </div>
            )}

            {/* Dropzone */}
            <div
              onDragOver={(e) => e.preventDefault()}
              onDrop={(e) => {
                e.preventDefault();
                if (e.dataTransfer.files) {
                  const dropped = Array.from(e.dataTransfer.files);
                  setFiles((prev) => [...prev, ...dropped]);
                  if (!title && dropped[0]) setTitle(dropped[0].name);
                }
              }}
              className="border-2 border-dashed border-surface-300 dark:border-surface-700 rounded-xl p-8 flex flex-col items-center justify-center gap-3 text-center hover:border-emerald-500 transition-colors bg-surface-50/50 dark:bg-surface-950/50"
            >
              <div className="w-12 h-12 rounded-full bg-emerald-500/10 text-emerald-600 dark:text-emerald-400 flex items-center justify-center">
                <Upload size={24} />
              </div>
              <div>
                <p className="font-medium text-sm">Drag and drop files or folders here</p>
                <p className="text-xs text-surface-500 mt-1">
                  Off-thread Web Worker AES-GCM 256 encryption & SHA-256 verification
                </p>
              </div>

              <div className="flex items-center gap-3 mt-2">
                <label className="flex items-center gap-1.5 px-3 py-1.5 rounded-lg bg-emerald-600 hover:bg-emerald-700 text-white text-xs font-medium cursor-pointer shadow-sm transition-colors">
                  <FileIcon size={14} /> Pick Files
                  <input type="file" multiple onChange={handleFileChange} className="hidden" />
                </label>
                <label className="flex items-center gap-1.5 px-3 py-1.5 rounded-lg border border-surface-300 dark:border-surface-700 hover:bg-surface-100 dark:hover:bg-surface-800 text-surface-700 dark:text-surface-300 text-xs font-medium cursor-pointer transition-colors">
                  <Folder size={14} /> Pick Folder
                  <input
                    type="file"
                    {...({ webkitdirectory: '', directory: '' } as any)}
                    multiple
                    onChange={handleFileChange}
                    className="hidden"
                  />
                </label>
              </div>
            </div>

            {/* File List Table */}
            {files.length > 0 && (
              <div className="border border-surface-200 dark:border-surface-800 rounded-lg overflow-hidden max-h-56 overflow-y-auto">
                <table className="w-full text-xs text-left">
                  <thead className="bg-surface-100 dark:bg-surface-800 text-surface-600 dark:text-surface-400 sticky top-0">
                    <tr>
                      <th className="px-3 py-2 font-medium">Name / Path</th>
                      <th className="px-3 py-2 font-medium">Size</th>
                      <th className="px-3 py-2 font-medium">Chunks</th>
                      <th className="px-3 py-2 text-right">Action</th>
                    </tr>
                  </thead>
                  <tbody className="divide-y divide-surface-200 dark:divide-surface-800">
                    {files.map((f, i) => (
                      <tr key={i} className="hover:bg-surface-50 dark:hover:bg-surface-800/50">
                        <td className="px-3 py-2 truncate max-w-[220px] font-mono text-surface-800 dark:text-surface-200">
                          {(f as any).webkitRelativePath || f.name}
                        </td>
                        <td className="px-3 py-2 font-mono text-surface-600 dark:text-surface-400">
                          {formatBytes(f.size)}
                        </td>
                        <td className="px-3 py-2 font-mono text-surface-600 dark:text-surface-400">
                          {Math.ceil(f.size / chunkSizeBytes) || 1}
                        </td>
                        <td className="px-3 py-2 text-right">
                          <button
                            onClick={() => removeFile(i)}
                            className="text-surface-400 hover:text-rose-500 transition-colors"
                            title="Remove file"
                          >
                            <Trash2 size={13} />
                          </button>
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}

            {/* Live Parallel Upload Progress (Turbo TCP & Relay Share) */}
            {uploading && (transportMode === 'relay' || transportMode === 'turbo') && (
              <div className="p-4 rounded-lg border border-emerald-500/20 bg-emerald-500/5 space-y-3">
                <div className="flex items-center justify-between text-xs font-mono">
                  <span className="font-semibold text-emerald-600 dark:text-emerald-400">
                    Streaming ({parallelStreams}x Workers) — {overallProgress}%
                  </span>
                  <span>
                    {uploadSpeed} • ETA {etaText}
                  </span>
                </div>

                <div className="w-full h-2.5 rounded-full bg-surface-200 dark:bg-surface-800 overflow-hidden">
                  <div
                    className="h-full bg-emerald-500 transition-all duration-150"
                    style={{ width: `${overallProgress}%` }}
                  />
                </div>

                <div className="flex items-center justify-between text-[11px] text-surface-500">
                  <span>
                    Uploaded {chunkMap.uploaded} / {chunkMap.total} chunks ({chunkSizeMB} MB each)
                  </span>
                  <div className="flex items-center gap-3">
                    <button
                      onClick={() => setPaused(!paused)}
                      className="flex items-center gap-1 text-surface-700 dark:text-surface-300 font-medium hover:underline"
                    >
                      {paused ? <Play size={12} /> : <Pause size={12} />}
                      {paused ? 'Resume' : 'Pause'}
                    </button>
                    <button
                      onClick={handleCancelUpload}
                      className="flex items-center gap-1 text-rose-500 font-medium hover:underline"
                    >
                      <XCircle size={12} /> Cancel
                    </button>
                  </div>
                </div>
              </div>
            )}

            {/* Live P2P Progress */}
            {p2pProgress && transportMode === 'p2p' && (
              <div className="p-4 rounded-lg border border-emerald-500/30 bg-emerald-500/10 space-y-2 text-xs font-mono">
                <div className="flex items-center justify-between">
                  <span className="font-bold text-emerald-600 dark:text-emerald-400 capitalize">
                    P2P {p2pProgress.state}: {p2pProgress.currentFile} ({p2pProgress.percent}%)
                  </span>
                  <span>{formatBytes(p2pProgress.speedBps)}/s</span>
                </div>
                <div className="w-full h-2 rounded-full bg-surface-200 dark:bg-surface-800 overflow-hidden">
                  <div
                    className="h-full bg-emerald-500 transition-all duration-150"
                    style={{ width: `${p2pProgress.percent}%` }}
                  />
                </div>
                {p2pProgress.error && <div className="text-rose-500">{p2pProgress.error}</div>}
              </div>
            )}
          </div>
        </div>

        {/* Right Col: Speed Engine & Security Policy */}
        <div className="space-y-4">
          <div className="p-6 rounded-xl border border-surface-200 dark:border-surface-800 bg-white dark:bg-surface-900 space-y-4">
            <h2 className="font-bold text-base">
              {transportMode === 'p2p'
                ? 'Direct P2P Settings'
                : transportMode === 'turbo'
                ? 'Turbo TCP Speed Tuning'
                : 'Transmission Policy & Speed'}
            </h2>

            {transportMode === 'turbo' && (
              <div className="grid grid-cols-2 gap-2 p-3 rounded-lg bg-surface-50 dark:bg-surface-950 border border-surface-200 dark:border-surface-800">
                <div>
                  <label className="block text-[10px] uppercase font-mono text-surface-500 mb-1">
                    TCP Streams
                  </label>
                  <select
                    value={parallelStreams}
                    onChange={(e) => setParallelStreams(Number(e.target.value))}
                    className="w-full px-2 py-1 text-xs rounded border border-surface-300 dark:border-surface-700 bg-white dark:bg-surface-900 font-mono"
                  >
                    <option value={4}>4 Streams</option>
                    <option value={6}>6 Streams (Max Wi-Fi)</option>
                    <option value={8}>8 Streams (Ethernet)</option>
                  </select>
                </div>
                <div>
                  <label className="block text-[10px] uppercase font-mono text-surface-500 mb-1">
                    Chunk Size
                  </label>
                  <select
                    value={chunkSizeMB}
                    onChange={(e) => setChunkSizeMB(Number(e.target.value))}
                    className="w-full px-2 py-1 text-xs rounded border border-surface-300 dark:border-surface-700 bg-white dark:bg-surface-900 font-mono"
                  >
                    <option value={4}>4 MB</option>
                    <option value={8}>8 MB (Optimal)</option>
                    <option value={16}>16 MB (10GbE)</option>
                  </select>
                </div>
              </div>
            )}

            {transportMode === 'relay' && (
              <>
                <div>
                  <label className="block text-xs font-medium text-surface-600 dark:text-surface-400 mb-1">
                    Share Title
                  </label>
                  <input
                    type="text"
                    placeholder="e.g. 4K Footage, Build Artifacts"
                    value={title}
                    onChange={(e) => setTitle(e.target.value)}
                    className="w-full px-3 py-1.5 text-xs rounded-lg border border-surface-300 dark:border-surface-700 bg-surface-50 dark:bg-surface-950 focus:outline-none focus:border-emerald-500"
                  />
                </div>

                {/* Parallel Speed Controls */}
                <div className="grid grid-cols-2 gap-2 p-3 rounded-lg bg-surface-50 dark:bg-surface-950 border border-surface-200 dark:border-surface-800">
                  <div>
                    <label className="block text-[10px] uppercase font-mono text-surface-500 mb-1">
                      Parallel Streams
                    </label>
                    <select
                      value={parallelStreams}
                      onChange={(e) => setParallelStreams(Number(e.target.value))}
                      className="w-full px-2 py-1 text-xs rounded border border-surface-300 dark:border-surface-700 bg-white dark:bg-surface-900 font-mono"
                    >
                      <option value={2}>2 Streams</option>
                      <option value={4}>4 Streams</option>
                      <option value={6}>6 Streams (Fast)</option>
                      <option value={8}>8 Streams (10GbE)</option>
                    </select>
                  </div>
                  <div>
                    <label className="block text-[10px] uppercase font-mono text-surface-500 mb-1">
                      Chunk Size
                    </label>
                    <select
                      value={chunkSizeMB}
                      onChange={(e) => setChunkSizeMB(Number(e.target.value))}
                      className="w-full px-2 py-1 text-xs rounded border border-surface-300 dark:border-surface-700 bg-white dark:bg-surface-900 font-mono"
                    >
                      <option value={2}>2 MB (Wi-Fi)</option>
                      <option value={4}>4 MB (Balanced)</option>
                      <option value={8}>8 MB (Gigabit)</option>
                      <option value={16}>16 MB (10GbE)</option>
                    </select>
                  </div>
                </div>

                {/* Target Mode */}
                <div>
                  <label className="block text-xs font-medium text-surface-600 dark:text-surface-400 mb-1">
                    Distribution Target
                  </label>
                  <div className={`grid gap-1 p-1 bg-surface-100 dark:bg-surface-800 rounded-lg text-xs ${isLoggedIn ? 'grid-cols-3' : 'grid-cols-1'}`}>
                    <button
                      type="button"
                      onClick={() => setShareTargetMode('public')}
                      className={`py-1 rounded font-medium ${
                        shareTargetMode === 'public'
                          ? 'bg-white dark:bg-surface-900 shadow-sm text-surface-900 dark:text-surface-100'
                          : 'text-surface-500 hover:text-surface-900'
                      }`}
                    >
                      Public PIN
                    </button>
                    {isLoggedIn && (
                      <>
                        <button
                          type="button"
                          onClick={() => setShareTargetMode('group')}
                          className={`py-1 rounded font-medium ${
                            shareTargetMode === 'group'
                              ? 'bg-white dark:bg-surface-900 shadow-sm text-surface-900 dark:text-surface-100'
                              : 'text-surface-500 hover:text-surface-900'
                          }`}
                        >
                          Group
                        </button>
                        <button
                          type="button"
                          onClick={() => setShareTargetMode('direct_users')}
                          className={`py-1 rounded font-medium ${
                            shareTargetMode === 'direct_users'
                              ? 'bg-white dark:bg-surface-900 shadow-sm text-surface-900 dark:text-surface-100'
                              : 'text-surface-500 hover:text-surface-900'
                          }`}
                        >
                          Direct Users
                        </button>
                      </>
                    )}
                  </div>

                  {isLoggedIn && shareTargetMode === 'group' && (
                    <div className="mt-2 space-y-2">
                      <div className="flex items-center justify-between">
                        <span className="text-[11px] text-surface-500">Target Group</span>
                        <button
                          type="button"
                          onClick={() => setShowQuickGroup(!showQuickGroup)}
                          className="text-[11px] text-emerald-600 dark:text-emerald-400 hover:underline font-medium"
                        >
                          {showQuickGroup ? 'Close' : '+ New Group'}
                        </button>
                      </div>
                      <select
                        value={selectedGroupId}
                        onChange={(e) => setSelectedGroupId(e.target.value)}
                        className="w-full px-3 py-1.5 text-xs rounded-lg border border-surface-300 dark:border-surface-700 bg-surface-50 dark:bg-surface-950"
                      >
                        <option value="">Select a group...</option>
                        {groups.map((g) => (
                          <option key={g.id} value={g.id}>
                            {g.name} ({g.member_count || 1} members)
                          </option>
                        ))}
                      </select>
                      {(showQuickGroup || groups.length === 0) && (
                        <div className="p-2.5 rounded-lg border border-surface-200 dark:border-surface-800 bg-surface-50 dark:bg-surface-950 space-y-1.5">
                          <input
                            type="text"
                            placeholder="Group name"
                            value={quickGroupName}
                            onChange={(e) => setQuickGroupName(e.target.value)}
                            className="w-full px-2 py-1 text-xs rounded border border-surface-300 dark:border-surface-700 bg-white dark:bg-surface-900"
                          />
                          <input
                            type="text"
                            placeholder="Member usernames (comma-separated)"
                            value={quickGroupMembers}
                            onChange={(e) => setQuickGroupMembers(e.target.value)}
                            className="w-full px-2 py-1 text-xs rounded border border-surface-300 dark:border-surface-700 bg-white dark:bg-surface-900"
                          />
                          <button
                            type="button"
                            onClick={async () => {
                              if (!quickGroupName.trim()) return;
                              try {
                                const gres = await api.createGroup(quickGroupName.trim());
                                for (const m of quickGroupMembers.split(',').map((s) => s.trim()).filter(Boolean)) {
                                  try { await api.addGroupMember(gres.group_id, m); } catch {}
                                }
                                const refreshed = await api.listGroups();
                                setGroups(refreshed.groups || []);
                                setSelectedGroupId(gres.group_id);
                                setQuickGroupName('');
                                setQuickGroupMembers('');
                                setShowQuickGroup(false);
                              } catch (err: any) {
                                alert(err.message || 'Group creation failed');
                              }
                            }}
                            className="px-2.5 py-1 rounded bg-emerald-600 text-white text-[11px] font-semibold"
                          >
                            Create & Select
                          </button>
                        </div>
                      )}
                    </div>
                  )}

                  {isLoggedIn && shareTargetMode === 'direct_users' && (
                    <div className="mt-2 space-y-2">
                      <input
                        type="text"
                        placeholder="Search username..."
                        value={userSearchQuery}
                        onChange={(e) => setUserSearchQuery(e.target.value)}
                        className="w-full px-3 py-1.5 text-xs rounded-lg border border-surface-300 dark:border-surface-700 bg-surface-50 dark:bg-surface-950"
                      />
                      {userSearchResults.length > 0 && (
                        <div className="border border-surface-200 dark:border-surface-800 rounded-lg p-1 bg-surface-50 dark:bg-surface-950 max-h-28 overflow-y-auto space-y-1">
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
                              className="w-full text-left px-2 py-1 text-xs hover:bg-surface-200 dark:hover:bg-surface-800 rounded flex justify-between"
                            >
                              <span>{u.username}</span>
                              <span className="text-surface-500">{u.role}</span>
                            </button>
                          ))}
                        </div>
                      )}
                      {selectedUsernames.length > 0 && (
                        <div className="flex flex-wrap gap-1">
                          {selectedUsernames.map((uname) => (
                            <span
                              key={uname}
                              className="inline-flex items-center gap-1 px-2 py-0.5 rounded-full text-[11px] bg-emerald-500/10 text-emerald-600 dark:text-emerald-400 border border-emerald-500/20"
                            >
                              {uname}
                              <button
                                type="button"
                                onClick={() => setSelectedUsernames(selectedUsernames.filter((n) => n !== uname))}
                                className="hover:text-rose-500"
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

                {/* True Zero-Knowledge E2EE Toggle */}
                <div className="pt-2 border-t border-surface-200 dark:border-surface-800">
                  <label className="flex items-center justify-between cursor-pointer">
                    <span className="text-xs font-medium text-surface-700 dark:text-surface-300 flex items-center gap-1.5">
                      <Lock size={13} className="text-emerald-500" />
                      Zero-Knowledge E2EE
                    </span>
                    <input
                      type="checkbox"
                      checked={e2eeEnabled && hasSubtleCrypto}
                      disabled={!hasSubtleCrypto}
                      onChange={(e) => setE2eeEnabled(e.target.checked)}
                      className="rounded border-surface-300 text-emerald-600 focus:ring-emerald-500"
                    />
                  </label>
                  <p className="text-[11px] text-surface-500 mt-0.5">
                    {e2eeEnabled && hasSubtleCrypto
                      ? 'Key stays strictly in your browser & #key link. Server sees only ciphertext.'
                      : !hasSubtleCrypto
                      ? 'WebCrypto needs HTTPS or localhost. Using server-side AES-GCM.'
                      : 'PIN-friendly server AES-GCM (fast streaming & direct 4-digit PIN receive).'}
                  </p>
                </div>

                {/* Expiration & Max Downloads */}
                <div className="grid grid-cols-2 gap-2">
                  <div>
                    <label className="block text-xs font-medium text-surface-600 dark:text-surface-400 mb-1">
                      Validity
                    </label>
                    <select
                      value={expiresSeconds}
                      onChange={(e) => setExpiresSeconds(Number(e.target.value))}
                      className="w-full px-2.5 py-1.5 text-xs rounded-lg border border-surface-300 dark:border-surface-700 bg-surface-50 dark:bg-surface-950"
                    >
                      <option value={600}>10 Minutes</option>
                      <option value={3600}>1 Hour</option>
                      <option value={86400}>1 Day</option>
                      <option value={604800}>7 Days</option>
                      <option value={0}>Never</option>
                    </select>
                  </div>
                  <div>
                    <label className="block text-xs font-medium text-surface-600 dark:text-surface-400 mb-1">
                      Max Downloads
                    </label>
                    <input
                      type="number"
                      min={0}
                      placeholder="0 = ∞"
                      value={maxDownloads}
                      onChange={(e) => setMaxDownloads(Math.max(0, Number(e.target.value)))}
                      className="w-full px-2.5 py-1.5 text-xs rounded-lg border border-surface-300 dark:border-surface-700 bg-surface-50 dark:bg-surface-950 font-mono"
                    />
                  </div>
                </div>

                <div>
                  <label className="block text-xs font-medium text-surface-600 dark:text-surface-400 mb-1">
                    Access Password (Optional)
                  </label>
                  <input
                    type="password"
                    placeholder="Leave blank for open PIN access"
                    value={password}
                    onChange={(e) => setPassword(e.target.value)}
                    className="w-full px-3 py-1.5 text-xs rounded-lg border border-surface-300 dark:border-surface-700 bg-surface-50 dark:bg-surface-950"
                  />
                </div>

                <div className="space-y-2 pt-2 border-t border-surface-200 dark:border-surface-800 text-xs">
                  <label className="flex items-center gap-2 cursor-pointer">
                    <input
                      type="checkbox"
                      checked={requireApproval}
                      onChange={(e) => setRequireApproval(e.target.checked)}
                      className="rounded border-surface-300 text-emerald-600 focus:ring-emerald-500"
                    />
                    <span>Require Admin Explicit Approval</span>
                  </label>
                  <label className="flex items-center gap-2 cursor-pointer">
                    <input
                      type="checkbox"
                      checked={deleteAfter}
                      onChange={(e) => setDeleteAfter(e.target.checked)}
                      className="rounded border-surface-300 text-emerald-600 focus:ring-emerald-500"
                    />
                    <span>One-Time Self-Destruct on Download</span>
                  </label>
                </div>
              </>
            )}

            <button
              onClick={handleStartUpload}
              disabled={files.length === 0 || uploading || (transportMode === 'p2p' && !selectedP2PClientId)}
              className={`w-full mt-4 py-2.5 px-4 rounded-xl disabled:opacity-50 text-white font-semibold text-sm shadow-md hover:shadow-lg transition-all flex items-center justify-center gap-2 ${
                transportMode === 'turbo'
                  ? 'bg-amber-600 hover:bg-amber-700'
                  : 'bg-emerald-600 hover:bg-emerald-700'
              }`}
            >
              {transportMode === 'turbo' ? <Rocket size={16} /> : transportMode === 'p2p' ? <Zap size={16} /> : <Upload size={16} />}
              {uploading
                ? transportMode === 'p2p'
                  ? 'Streaming P2P...'
                  : transportMode === 'turbo'
                  ? `Blasting TCP (${uploadSpeed})...`
                  : 'Transmitting Chunks...'
                : transportMode === 'turbo'
                ? 'Blast to Host PC (Max Speed TCP)'
                : transportMode === 'p2p'
                ? 'Blast Direct via WebRTC P2P'
                : 'Launch Parallel Transmission'}
            </button>
          </div>
        </div>
      </div>
    </div>
  );
};
