// Dedicated Web Worker for Off-Thread AES-GCM 256 Encryption/Decryption & SHA-256 Hashing
// Uses zero-copy Transferable ArrayBuffers to keep the UI at 60fps during Gigabit/10GbE transfers.

function b64urlEncode(buf: ArrayBuffer): string {
  const bytes = new Uint8Array(buf);
  let binary = '';
  const chunk = 0x8000;
  for (let i = 0; i < bytes.byteLength; i += chunk) {
    binary += String.fromCharCode(...bytes.subarray(i, i + chunk));
  }
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

function b64urlDecode(str: string): Uint8Array {
  let base64 = str.replace(/-/g, '+').replace(/_/g, '/');
  while (base64.length % 4) base64 += '=';
  const binary = atob(base64);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
  return bytes;
}

async function sha256Hex(buf: ArrayBuffer): Promise<string> {
  const hashBuffer = await crypto.subtle.digest('SHA-256', buf);
  const arr = new Uint8Array(hashBuffer);
  let hex = '';
  for (let i = 0; i < arr.length; i++) hex += arr[i].toString(16).padStart(2, '0');
  return hex;
}

const keyCache = new Map<string, CryptoKey>();

async function getKey(rawKeyB64: string): Promise<CryptoKey> {
  const cached = keyCache.get(rawKeyB64);
  if (cached) return cached;
  const raw = b64urlDecode(rawKeyB64);
  const key = await crypto.subtle.importKey('raw', raw.buffer as ArrayBuffer, { name: 'AES-GCM' }, false, ['encrypt', 'decrypt']);
  keyCache.set(rawKeyB64, key);
  return key;
}

self.onmessage = async (event: MessageEvent) => {
  const { id, op, rawKeyB64, buffer, nonceB64 } = event.data;
  try {
    if (op === 'encrypt') {
      const key = await getKey(rawKeyB64);
      const plainSha = await sha256Hex(buffer);
      const nonce = crypto.getRandomValues(new Uint8Array(12));
      const ciphertext = await crypto.subtle.encrypt({ name: 'AES-GCM', iv: nonce.buffer as ArrayBuffer }, key, buffer);
      const cipherBytes = new Uint8Array(ciphertext);
      const payload = new Uint8Array(12 + cipherBytes.length);
      payload.set(nonce, 0);
      payload.set(cipherBytes, 12);
      const cipherSha = await sha256Hex(payload.buffer as ArrayBuffer);
      const nB64 = b64urlEncode(nonce.buffer as ArrayBuffer);
      (self as any).postMessage(
        { id, ok: true, payload: payload.buffer, nonceB64: nB64, plainSha, cipherSha },
        [payload.buffer]
      );
    } else if (op === 'decrypt') {
      const key = await getKey(rawKeyB64);
      let nonce: Uint8Array;
      let cipherBytes: ArrayBuffer;
      if (buffer.byteLength > 12 && (!nonceB64 || nonceB64 === 'auto')) {
        nonce = new Uint8Array(buffer.slice(0, 12));
        cipherBytes = buffer.slice(12);
      } else if (nonceB64) {
        nonce = b64urlDecode(nonceB64);
        cipherBytes = buffer;
      } else {
        throw new Error('Missing nonce');
      }
      const plain = await crypto.subtle.decrypt({ name: 'AES-GCM', iv: nonce.buffer as ArrayBuffer }, key, cipherBytes);
      (self as any).postMessage({ id, ok: true, plain }, [plain]);
    } else if (op === 'sha256') {
      const sha = await sha256Hex(buffer);
      (self as any).postMessage({ id, ok: true, sha });
    }
  } catch (err: any) {
    (self as any).postMessage({ id, ok: false, error: err?.message || 'Worker crypto error' });
  }
};
