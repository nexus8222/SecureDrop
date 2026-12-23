// SecureDrop LAN v3.1 — Client-Side E2EE, Browser Compression, Parallel Range Download & QoS Utilities

import { hasSubtleCrypto, b64urlEncode, b64urlDecode } from './crypto';

// 1. Optional End-to-End Encryption for DMs & Shared Clipboard (PBKDF2 -> AES-256-GCM)
async function derivePassKey(passphrase: string, saltBytes: Uint8Array): Promise<CryptoKey> {
  const enc = new TextEncoder();
  const baseKey = await crypto.subtle.importKey('raw', enc.encode(passphrase), 'PBKDF2', false, ['deriveKey']);
  return crypto.subtle.deriveKey(
    { name: 'PBKDF2', salt: saltBytes.buffer as ArrayBuffer, iterations: 60000, hash: 'SHA-256' },
    baseKey,
    { name: 'AES-GCM', length: 256 },
    false,
    ['encrypt', 'decrypt']
  );
}

export async function encryptTextE2EE(plaintext: string, passphrase: string): Promise<string> {
  if (!hasSubtleCrypto || !passphrase) return plaintext;
  const salt = crypto.getRandomValues(new Uint8Array(12));
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const key = await derivePassKey(passphrase, salt);
  const ct = await crypto.subtle.encrypt({ name: 'AES-GCM', iv: iv.buffer as ArrayBuffer }, key, new TextEncoder().encode(plaintext));
  return `e2ee:${b64urlEncode(salt.buffer as ArrayBuffer)}.${b64urlEncode(iv.buffer as ArrayBuffer)}.${b64urlEncode(ct)}`;
}

export async function decryptTextE2EE(payload: string, passphrase: string): Promise<string> {
  if (!payload.startsWith('e2ee:')) return payload;
  if (!hasSubtleCrypto || !passphrase) return '[Encrypted Message — Enter Shared Key]';
  try {
    const [, rest] = payload.split('e2ee:');
    const [saltB64, ivB64, ctB64] = rest.split('.');
    const salt = b64urlDecode(saltB64);
    const iv = b64urlDecode(ivB64);
    const ct = b64urlDecode(ctB64);
    const key = await derivePassKey(passphrase, salt);
    const pt = await crypto.subtle.decrypt({ name: 'AES-GCM', iv: iv.buffer as ArrayBuffer }, key, ct.buffer as ArrayBuffer);
    return new TextDecoder().decode(pt);
  } catch {
    return '[Unable to Decrypt — Wrong Key]';
  }
}

// 2. Fast File Fingerprint Hash for Instant Content-Addressable Deduplication (CAS)
export async function computeQuickCasId(file: File): Promise<string> {
  const sampleSize = 1024 * 1024;
  const head = await file.slice(0, Math.min(sampleSize, file.size)).arrayBuffer();
  const tail = file.size > sampleSize ? await file.slice(file.size - Math.min(sampleSize, file.size), file.size).arrayBuffer() : new ArrayBuffer(0);
  const sizeBytes = new TextEncoder().encode(`:${file.size}:`);
  const combined = new Uint8Array(head.byteLength + sizeBytes.byteLength + tail.byteLength);
  combined.set(new Uint8Array(head), 0);
  combined.set(sizeBytes, head.byteLength);
  combined.set(new Uint8Array(tail), head.byteLength + sizeBytes.byteLength);
  if (hasSubtleCrypto) {
    const h = await crypto.subtle.digest('SHA-256', combined.buffer);
    return Array.from(new Uint8Array(h)).map((b) => b.toString(16).padStart(2, '0')).join('');
  }
  return `${file.size}_${file.lastModified}_${file.name}`;
}

// 3. Browser-Native Streaming Compression (CompressionStream API)
const INCOMP_EXT = /\.(mp4|mkv|avi|mov|webm|mp3|aac|flac|jpg|jpeg|png|webp|gif|zip|7z|rar|gz|bz2|xz|zst|iso|pdf)$/i;

export async function maybeGzipBlob(blob: Blob, filename: string): Promise<{ body: Blob; compressed: boolean }> {
  if (INCOMP_EXT.test(filename) || typeof (window as any).CompressionStream !== 'function' || blob.size < 4096) {
    return { body: blob, compressed: false };
  }
  try {
    const cs = new (window as any).CompressionStream('gzip');
    const stream = blob.stream().pipeThrough(cs);
    const compressedBlob = await new Response(stream).blob();
    if (compressedBlob.size < blob.size * 0.92) {
      return { body: compressedBlob, compressed: true };
    }
  } catch {}
  return { body: blob, compressed: false };
}

// 4. Multi-Stream Parallel Byte-Range Downloader (6x concurrent streams, constant RAM via File System Access API!)
export async function parallelRangeDownload(params: {
  url: string;
  filename: string;
  size: number;
  streams?: number;
  onProgress?: (pct: number, speedBps: number) => void;
}): Promise<void> {
  const { url, filename, size, streams = 6, onProgress } = params;
  const chunkSize = 8 * 1024 * 1024;
  const chunkCount = Math.max(1, Math.ceil(size / chunkSize));
  const startTime = performance.now();
  let bytesDone = 0;

  let writable: any = null;
  if (typeof (window as any).showSaveFilePicker === 'function') {
    try {
      const handle = await (window as any).showSaveFilePicker({ suggestedName: filename });
      writable = await handle.createWritable();
    } catch (e: any) {
      if (e?.name === 'AbortError') return;
    }
  }

  const fetchRange = async (idx: number): Promise<ArrayBuffer> => {
    const start = idx * chunkSize;
    const end = Math.min(size - 1, (idx + 1) * chunkSize - 1);
    const res = await fetch(url, { headers: { Range: `bytes=${start}-${end}` } });
    if (!res.ok && res.status !== 206) throw new Error(`HTTP ${res.status}`);
    return res.arrayBuffer();
  };

  if (writable && size > 0) {
    const WINDOW = Math.max(2, Math.min(streams, chunkCount));
    const inFlight = new Map<number, Promise<ArrayBuffer>>();
    for (let i = 0; i < Math.min(WINDOW, chunkCount); i++) inFlight.set(i, fetchRange(i));
    try {
      for (let idx = 0; idx < chunkCount; idx++) {
        const buf = await inFlight.get(idx)!;
        inFlight.delete(idx);
        if (idx + WINDOW < chunkCount) inFlight.set(idx + WINDOW, fetchRange(idx + WINDOW));
        await writable.write(buf);
        bytesDone += buf.byteLength;
        const elapsed = Math.max((performance.now() - startTime) / 1000, 0.001);
        onProgress?.(Math.min(100, Math.round((bytesDone / size) * 100)), bytesDone / elapsed);
      }
      await writable.close();
      return;
    } catch (err) {
      await writable.abort?.().catch(() => {});
      throw err;
    }
  }

  // Fallback for browsers without File System Access API
  const parts: ArrayBuffer[] = new Array(chunkCount);
  let cursor = 0;
  await Promise.all(
    Array.from({ length: Math.min(streams, chunkCount) }, async () => {
      while (true) {
        const idx = cursor++;
        if (idx >= chunkCount) break;
        const buf = await fetchRange(idx);
        parts[idx] = buf;
        bytesDone += buf.byteLength;
        const elapsed = Math.max((performance.now() - startTime) / 1000, 0.001);
        onProgress?.(size ? Math.min(100, Math.round((bytesDone / size) * 100)) : 100, bytesDone / elapsed);
      }
    })
  );
  const blob = new Blob(parts);
  const a = document.createElement('a');
  const objUrl = URL.createObjectURL(blob);
  a.href = objUrl;
  a.download = filename;
  document.body.appendChild(a);
  a.click();
  document.body.removeChild(a);
  setTimeout(() => URL.revokeObjectURL(objUrl), 10000);
}

// 5. Token-bucket QoS rate limiter helper
export async function applyQosThrottle(bytesSent: number, capMBps: number, startTimeMs: number): Promise<void> {
  if (capMBps <= 0) return;
  const targetBytesPerSec = capMBps * 1024 * 1024;
  const expectedMs = (bytesSent / targetBytesPerSec) * 1000;
  const actualMs = performance.now() - startTimeMs;
  if (expectedMs > actualMs + 15) {
    await new Promise((r) => setTimeout(r, Math.min(500, expectedMs - actualMs)));
  }
}
