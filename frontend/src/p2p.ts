// Blazing-Fast Zero-Disk WebRTC DataChannel P2P File Engine (10GB+ Disk-Streaming Capable)
// - Sender: Reads 8 MB super-blocks via double-buffered File.slice (eliminates Android
//   ContentResolver per-packet Binder IPC overhead!) and feeds SCTP synchronously from RAM.
// - Receiver: Coalesces incoming SCTP packets into 4 MB write batches before flushing to
//   FileSystemWritableFileStream (eliminates 250x Chrome disk IPC overhead!).

const READ_BLOCK_SIZE = 8 * 1024 * 1024;  // 8 MB file read-ahead super-block
const MAX_SCTP_PACKET = 128 * 1024;       // Clamped to peer sctp.maxMessageSize
const HIGH_WATERMARK = 12 * 1024 * 1024;  // 12 MB send buffer ceiling
const LOW_WATERMARK = 3 * 1024 * 1024;    // 3 MB resume threshold
const DISK_WRITE_BATCH = 4 * 1024 * 1024; // 4 MB coalesced disk write batch

export interface P2PProgress {
  percent: number;
  bytesDone: number;
  totalBytes: number;
  speedBps: number;
  etaSeconds: number;
  currentFile: string;
  diskStreaming: boolean;
  state: 'offering' | 'connecting' | 'transferring' | 'completed' | 'rejected' | 'error';
  error?: string;
}

export const supportsDiskStreaming =
  typeof window !== 'undefined' && typeof (window as any).showSaveFilePicker === 'function';

export async function promptSaveHandlesForOffer(
  files: { name: string; size: number; mime: string }[]
): Promise<{ handles: Map<number, any>; aborted: boolean }> {
  const handles = new Map<number, any>();
  if (!supportsDiskStreaming) return { handles, aborted: false };

  if (files.length === 1) {
    try {
      const handle = await (window as any).showSaveFilePicker({
        suggestedName: files[0].name,
      });
      handles.set(0, handle);
    } catch (err: any) {
      if (err?.name === 'AbortError') return { handles, aborted: true };
    }
    return { handles, aborted: false };
  }

  if (typeof (window as any).showDirectoryPicker === 'function') {
    try {
      const dirHandle = await (window as any).showDirectoryPicker({ mode: 'readwrite' });
      for (let i = 0; i < files.length; i++) {
        const safeName = files[i].name.replace(/[\\/]/g, '_') || `file_${i}`;
        const fHandle = await dirHandle.getFileHandle(safeName, { create: true });
        handles.set(i, fHandle);
      }
    } catch (err: any) {
      if (err?.name === 'AbortError') return { handles, aborted: true };
    }
  }
  return { handles, aborted: false };
}

export function createP2PSender(params: {
  targetClientId: string;
  files: File[];
  sendSignal: (msg: Record<string, any>) => boolean;
  subscribe: (fn: (data: any) => void) => () => void;
  onProgress: (p: P2PProgress) => void;
}): { cancel: () => void } {
  const { targetClientId, files, sendSignal, subscribe, onProgress } = params;
  const transferId = `p2p_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`;
  const totalBytes = files.reduce((a, f) => a + f.size, 0);

  let pc: RTCPeerConnection | null = null;
  let dc: RTCDataChannel | null = null;
  let cancelled = false;
  let unsub: (() => void) | null = null;

  const cleanup = () => {
    if (unsub) unsub();
    try { dc?.close(); } catch {}
    try { pc?.close(); } catch {}
  };

  onProgress({
    percent: 0,
    bytesDone: 0,
    totalBytes,
    speedBps: 0,
    etaSeconds: 0,
    currentFile: files[0]?.name || '',
    diskStreaming: true,
    state: 'offering',
  });

  sendSignal({
    type: 'p2p_file_offer',
    target_client_id: targetClientId,
    transfer_id: transferId,
    payload: {
      files: files.map((f) => ({ name: f.name, size: f.size, mime: f.type || 'application/octet-stream' })),
      total_size: totalBytes,
    },
  });

  const startWebRTC = async () => {
    onProgress({
      percent: 0,
      bytesDone: 0,
      totalBytes,
      speedBps: 0,
      etaSeconds: 0,
      currentFile: files[0]?.name || '',
      diskStreaming: true,
      state: 'connecting',
    });

    pc = new RTCPeerConnection({ iceServers: [] });
    dc = pc.createDataChannel('securedrop-p2p', { ordered: true });
    dc.binaryType = 'arraybuffer';
    dc.bufferedAmountLowThreshold = LOW_WATERMARK;

    pc.onicecandidate = (e) => {
      if (e.candidate) {
        sendSignal({
          type: 'rtc_ice',
          target_client_id: targetClientId,
          transfer_id: transferId,
          payload: e.candidate,
        });
      }
    };

    const waitForDrain = () =>
      new Promise<void>((res) => {
        if (!dc || dc.readyState !== 'open' || dc.bufferedAmount <= LOW_WATERMARK) return res();
        const onLow = () => {
          dc?.removeEventListener('bufferedamountlow', onLow);
          res();
        };
        dc.addEventListener('bufferedamountlow', onLow);
      });

    dc.onopen = async () => {
      const startTime = performance.now();
      let bytesDone = 0;
      let lastUiUpdate = 0;

      const negotiatedMax = pc?.sctp?.maxMessageSize || 65536;
      const packetSize = Math.max(16 * 1024, Math.min(MAX_SCTP_PACKET, Math.floor(negotiatedMax) - 1024));

      try {
        for (let i = 0; i < files.length; i++) {
          if (cancelled) return;
          const file = files[i];
          dc!.send(
            JSON.stringify({
              kind: 'file_start',
              index: i,
              name: file.name,
              size: file.size,
              mime: file.type || 'application/octet-stream',
            })
          );

          // Read 8 MB super-blocks asynchronously (only 125 IPC reads per GB on Android!)
          let fileOffset = 0;
          let nextBlockPromise: Promise<ArrayBuffer> | null =
            file.size > 0 ? file.slice(0, Math.min(READ_BLOCK_SIZE, file.size)).arrayBuffer() : null;

          while (nextBlockPromise) {
            if (cancelled || !dc || dc.readyState !== 'open') return;
            const blockBuf = await nextBlockPromise;
            fileOffset += blockBuf.byteLength;
            nextBlockPromise =
              fileOffset < file.size
                ? file.slice(fileOffset, Math.min(fileOffset + READ_BLOCK_SIZE, file.size)).arrayBuffer()
                : null;

            const blockView = new Uint8Array(blockBuf);
            let pos = 0;
            while (pos < blockView.byteLength) {
              if (cancelled || !dc || dc.readyState !== 'open') return;
              if (dc.bufferedAmount > HIGH_WATERMARK) {
                await waitForDrain();
              }
              const end = Math.min(pos + packetSize, blockView.byteLength);
              dc.send(blockView.subarray(pos, end));
              bytesDone += end - pos;
              pos = end;

              const nowMs = performance.now();
              if (nowMs - lastUiUpdate > 150 || bytesDone >= totalBytes) {
                lastUiUpdate = nowMs;
                const elapsed = Math.max((nowMs - startTime) / 1000, 0.001);
                const speedBps = bytesDone / elapsed;
                const etaSeconds = speedBps > 0 ? Math.max(0, (totalBytes - bytesDone) / speedBps) : 0;
                onProgress({
                  percent: totalBytes ? Math.min(100, Math.round((bytesDone / totalBytes) * 100)) : 100,
                  bytesDone,
                  totalBytes,
                  speedBps,
                  etaSeconds,
                  currentFile: file.name,
                  diskStreaming: true,
                  state: 'transferring',
                });
              }
            }
          }

          dc!.send(JSON.stringify({ kind: 'file_end', index: i }));
        }

        dc!.send(JSON.stringify({ kind: 'all_done' }));
        const elapsed = Math.max((performance.now() - startTime) / 1000, 0.001);
        onProgress({
          percent: 100,
          bytesDone: totalBytes,
          totalBytes,
          speedBps: totalBytes / elapsed,
          etaSeconds: 0,
          currentFile: files[files.length - 1]?.name || '',
          diskStreaming: true,
          state: 'completed',
        });
        setTimeout(cleanup, 1500);
      } catch (err: any) {
        onProgress({
          percent: 0,
          bytesDone,
          totalBytes,
          speedBps: 0,
          etaSeconds: 0,
          currentFile: '',
          diskStreaming: true,
          state: 'error',
          error: err?.message || 'P2P stream interrupted',
        });
        cleanup();
      }
    };

    const offer = await pc.createOffer();
    await pc.setLocalDescription(offer);
    sendSignal({
      type: 'rtc_offer',
      target_client_id: targetClientId,
      transfer_id: transferId,
      payload: offer,
    });
  };

  unsub = subscribe(async (msg) => {
    if (msg.transfer_id !== transferId) return;
    if (msg.type === 'p2p_file_accept') {
      await startWebRTC();
    } else if (msg.type === 'p2p_file_reject') {
      onProgress({
        percent: 0,
        bytesDone: 0,
        totalBytes,
        speedBps: 0,
        etaSeconds: 0,
        currentFile: '',
        diskStreaming: true,
        state: 'rejected',
        error: msg.payload?.reason || 'Recipient declined transfer',
      });
      cleanup();
    } else if (msg.type === 'rtc_answer' && pc) {
      await pc.setRemoteDescription(new RTCSessionDescription(msg.payload));
    } else if (msg.type === 'rtc_ice' && pc && msg.payload) {
      try {
        await pc.addIceCandidate(new RTCIceCandidate(msg.payload));
      } catch {}
    }
  });

  return {
    cancel: () => {
      cancelled = true;
      sendSignal({ type: 'p2p_cancel', target_client_id: targetClientId, transfer_id: transferId });
      cleanup();
    },
  };
}

export function acceptP2POffer(params: {
  transferId: string;
  fromClientId: string;
  totalSize: number;
  saveHandles?: Map<number, any>;
  sendSignal: (msg: Record<string, any>) => boolean;
  subscribe: (fn: (data: any) => void) => () => void;
  onProgress: (p: P2PProgress) => void;
}): { cancel: () => void } {
  const { transferId, fromClientId, totalSize, saveHandles, sendSignal, subscribe, onProgress } = params;
  const pc = new RTCPeerConnection({ iceServers: [] });
  const usingDiskStream = Boolean(saveHandles && saveHandles.size > 0);
  let unsub: (() => void) | null = null;
  let currentFileMeta: { index: number; name: string; size: number; mime: string } | null = null;
  let currentWritable: any = null;
  let currentParts: ArrayBuffer[] = [];

  // Coalesced disk-write accumulator (flushes every 4 MB instead of every 64 KB!)
  let diskBatchParts: ArrayBuffer[] = [];
  let diskBatchBytes = 0;

  let writeChain: Promise<void> = Promise.resolve();
  let bytesDone = 0;
  let startTime = performance.now();
  let lastUiUpdate = 0;

  const flushDiskBatch = () => {
    if (diskBatchParts.length === 0) return;
    const batch = diskBatchParts;
    diskBatchParts = [];
    diskBatchBytes = 0;
    const blob = new Blob(batch);
    writeChain = writeChain.then(async () => {
      if (currentWritable) {
        await currentWritable.write(blob);
      }
    });
  };

  const cleanup = () => {
    if (unsub) unsub();
    try { currentWritable?.abort?.(); } catch {}
    try { pc.close(); } catch {}
  };

  onProgress({
    percent: 0,
    bytesDone: 0,
    totalBytes: totalSize,
    speedBps: 0,
    etaSeconds: 0,
    currentFile: 'Connecting directly...',
    diskStreaming: usingDiskStream,
    state: 'connecting',
  });

  pc.onicecandidate = (e) => {
    if (e.candidate) {
      sendSignal({
        type: 'rtc_ice',
        target_client_id: fromClientId,
        transfer_id: transferId,
        payload: e.candidate,
      });
    }
  };

  pc.ondatachannel = (ev) => {
    const dc = ev.channel;
    dc.binaryType = 'arraybuffer';
    startTime = performance.now();

    dc.onmessage = (mEv) => {
      if (typeof mEv.data === 'string') {
        try {
          const ctrl = JSON.parse(mEv.data);
          if (ctrl.kind === 'file_start') {
            currentFileMeta = { index: ctrl.index, name: ctrl.name, size: ctrl.size, mime: ctrl.mime };
            currentParts = [];
            diskBatchParts = [];
            diskBatchBytes = 0;
            const handle = saveHandles?.get(ctrl.index);
            if (handle && typeof handle.createWritable === 'function') {
              writeChain = writeChain.then(async () => {
                currentWritable = await handle.createWritable();
              });
            } else {
              currentWritable = null;
            }
          } else if (ctrl.kind === 'file_end' && currentFileMeta) {
            flushDiskBatch();
            const metaSnapshot = { ...currentFileMeta };
            const partsSnapshot = currentParts;
            currentParts = [];
            writeChain = writeChain.then(async () => {
              if (currentWritable) {
                await currentWritable.close();
                currentWritable = null;
              } else {
                const blob = new Blob(partsSnapshot, { type: metaSnapshot.mime || 'application/octet-stream' });
                const url = URL.createObjectURL(blob);
                const a = document.createElement('a');
                a.href = url;
                a.download = metaSnapshot.name;
                document.body.appendChild(a);
                a.click();
                document.body.removeChild(a);
                setTimeout(() => URL.revokeObjectURL(url), 10000);
              }
            });
          } else if (ctrl.kind === 'all_done') {
            flushDiskBatch();
            writeChain = writeChain.then(() => {
              const elapsed = Math.max((performance.now() - startTime) / 1000, 0.001);
              onProgress({
                percent: 100,
                bytesDone: totalSize,
                totalBytes: totalSize,
                speedBps: totalSize / elapsed,
                etaSeconds: 0,
                currentFile: currentFileMeta?.name || 'Complete',
                diskStreaming: usingDiskStream,
                state: 'completed',
              });
              setTimeout(cleanup, 1000);
            });
          }
        } catch {}
      } else if (mEv.data instanceof ArrayBuffer) {
        const chunkBuf = mEv.data;
        bytesDone += chunkBuf.byteLength;

        if (usingDiskStream) {
          diskBatchParts.push(chunkBuf);
          diskBatchBytes += chunkBuf.byteLength;
          if (diskBatchBytes >= DISK_WRITE_BATCH) {
            flushDiskBatch();
          }
        } else {
          currentParts.push(chunkBuf);
        }

        const nowMs = performance.now();
        if (nowMs - lastUiUpdate > 150 || bytesDone >= totalSize) {
          lastUiUpdate = nowMs;
          const elapsed = Math.max((nowMs - startTime) / 1000, 0.001);
          const speedBps = bytesDone / elapsed;
          const etaSeconds = speedBps > 0 ? Math.max(0, (totalSize - bytesDone) / speedBps) : 0;
          onProgress({
            percent: totalSize ? Math.min(100, Math.round((bytesDone / totalSize) * 100)) : 100,
            bytesDone,
            totalBytes: totalSize,
            speedBps,
            etaSeconds,
            currentFile: currentFileMeta?.name || 'Receiving...',
            diskStreaming: usingDiskStream,
            state: 'transferring',
          });
        }
      }
    };
  };

  unsub = subscribe(async (msg) => {
    if (msg.transfer_id !== transferId) return;
    if (msg.type === 'rtc_offer') {
      await pc.setRemoteDescription(new RTCSessionDescription(msg.payload));
      const answer = await pc.createAnswer();
      await pc.setLocalDescription(answer);
      sendSignal({
        type: 'rtc_answer',
        target_client_id: fromClientId,
        transfer_id: transferId,
        payload: answer,
      });
    } else if (msg.type === 'rtc_ice' && msg.payload) {
      try {
        await pc.addIceCandidate(new RTCIceCandidate(msg.payload));
      } catch {}
    } else if (msg.type === 'p2p_cancel') {
      onProgress({
        percent: 0,
        bytesDone,
        totalBytes: totalSize,
        speedBps: 0,
        etaSeconds: 0,
        currentFile: '',
        diskStreaming: usingDiskStream,
        state: 'error',
        error: 'Sender cancelled transfer',
      });
      cleanup();
    }
  });

  sendSignal({
    type: 'p2p_file_accept',
    target_client_id: fromClientId,
    transfer_id: transferId,
  });

  return {
    cancel: () => {
      sendSignal({ type: 'p2p_cancel', target_client_id: fromClientId, transfer_id: transferId });
      cleanup();
    },
  };
}
