import React, { useState, useEffect, useRef } from 'react';
import {
  Image as ImageIcon,
  Play,
  Pause,
  ChevronLeft,
  ChevronRight,
  Film,
  Music,
  RefreshCw,
  Lock,
} from 'lucide-react';
import { api, formatBytes, getLocalShareKey } from '../api';
import { GalleryMediaItem } from '../types';

export const MediaGalleryTerminal: React.FC = () => {
  const [mediaItems, setMediaItems] = useState<GalleryMediaItem[]>([]);
  const [loading, setLoading] = useState(true);

  const [activeMediaTab, setActiveMediaTab] = useState<'images' | 'audio' | 'video'>('images');
  const [slideshowIndex, setSlideshowIndex] = useState(0);
  const [slideshowPlaying, setSlideshowPlaying] = useState(false);
  const [activeAudioIndex, setActiveAudioIndex] = useState<number>(0);
  const audioRef = useRef<HTMLAudioElement | null>(null);

  const fetchMedia = async () => {
    setLoading(true);
    try {
      const res = await api.getGallery();
      setMediaItems(res.items || []);
    } catch {
      setMediaItems([]);
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    fetchMedia();
  }, []);

  // Only render directly streamable items (server-encrypted or browser-E2EE where we have the local key)
  const streamableItems = mediaItems.filter((m) => {
    if (m.encryption_mode !== 'browser-aes-gcm') return true;
    return Boolean(getLocalShareKey(m.share_token));
  });

  const getStreamUrl = (item: GalleryMediaItem, download = false) => {
    const params = new URLSearchParams();
    if (download) params.set('download', 'true');
    if (item.encryption_mode === 'browser-aes-gcm') {
      const k = getLocalShareKey(item.share_token);
      if (k) params.set('key', k);
    }
    const qs = params.toString();
    return `/api/shares/${item.share_token}/files/${item.file_id}/stream${qs ? `?${qs}` : ''}`;
  };

  const imageItems = streamableItems.filter((m) => m.mime.startsWith('image/'));
  const audioItems = streamableItems.filter((m) => m.mime.startsWith('audio/'));
  const videoItems = streamableItems.filter((m) => m.mime.startsWith('video/'));

  useEffect(() => {
    if (slideshowIndex >= imageItems.length && imageItems.length > 0) {
      setSlideshowIndex(0);
    }
  }, [imageItems.length, slideshowIndex]);

  useEffect(() => {
    if (!slideshowPlaying || imageItems.length === 0) return;
    const timer = setInterval(() => {
      setSlideshowIndex((prev) => (prev + 1) % imageItems.length);
    }, 4000);
    return () => clearInterval(timer);
  }, [slideshowPlaying, imageItems.length]);

  const hiddenE2EECount = mediaItems.length - streamableItems.length;

  return (
    <div className="space-y-6">
      <div className="p-6 rounded-xl border border-surface-200 dark:border-surface-800 bg-white dark:bg-surface-900 space-y-4">
        <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3">
          <div>
            <h2 className="font-bold text-lg">Media &amp; RFC 7233 Streaming Gallery</h2>
            <p className="text-xs text-surface-500">
              Low-latency byte-range media streaming, image slideshow, and continuous audio playlist.
            </p>
          </div>

          <div className="flex items-center gap-2">
            <div className="flex gap-1 p-1 bg-surface-100 dark:bg-surface-800 rounded-lg text-xs font-medium">
              <button
                onClick={() => setActiveMediaTab('images')}
                className={`px-3 py-1 rounded flex items-center gap-1.5 ${
                  activeMediaTab === 'images'
                    ? 'bg-white dark:bg-surface-900 shadow-sm text-surface-900 dark:text-surface-100'
                    : 'text-surface-500 hover:text-surface-900'
                }`}
              >
                <ImageIcon size={13} /> Images ({imageItems.length})
              </button>
              <button
                onClick={() => setActiveMediaTab('audio')}
                className={`px-3 py-1 rounded flex items-center gap-1.5 ${
                  activeMediaTab === 'audio'
                    ? 'bg-white dark:bg-surface-900 shadow-sm text-surface-900 dark:text-surface-100'
                    : 'text-surface-500 hover:text-surface-900'
                }`}
              >
                <Music size={13} /> Audio ({audioItems.length})
              </button>
              <button
                onClick={() => setActiveMediaTab('video')}
                className={`px-3 py-1 rounded flex items-center gap-1.5 ${
                  activeMediaTab === 'video'
                    ? 'bg-white dark:bg-surface-900 shadow-sm text-surface-900 dark:text-surface-100'
                    : 'text-surface-500 hover:text-surface-900'
                }`}
              >
                <Film size={13} /> Videos ({videoItems.length})
              </button>
            </div>
            <button
              onClick={fetchMedia}
              className="p-2 rounded-lg border border-surface-300 dark:border-surface-700 hover:bg-surface-100 dark:hover:bg-surface-800"
              title="Refresh Gallery"
            >
              <RefreshCw size={14} className={loading ? 'animate-spin' : ''} />
            </button>
          </div>
        </div>

        {hiddenE2EECount > 0 && (
          <div className="p-2.5 rounded-lg bg-surface-50 dark:bg-surface-950 border border-surface-200 dark:border-surface-800 text-[11px] text-surface-500 flex items-center gap-2">
            <Lock size={12} className="text-emerald-500 shrink-0" />
            <span>
              {hiddenE2EECount} Zero-Knowledge E2EE media file(s) are hidden because their decryption key is not stored in this browser.
            </span>
          </div>
        )}

        {loading ? (
          <div className="py-12 text-center text-xs text-surface-500 font-mono">Scanning accessible media payloads...</div>
        ) : activeMediaTab === 'images' ? (
          <div className="space-y-4">
            {imageItems.length === 0 ? (
              <div className="py-12 border-2 border-dashed border-surface-200 dark:border-surface-800 rounded-xl text-center text-xs text-surface-500">
                No image files in your active shares yet.
              </div>
            ) : (
              <div className="space-y-3">
                <div className="relative aspect-video max-h-[460px] bg-black/90 rounded-2xl overflow-hidden flex items-center justify-center border border-surface-200 dark:border-surface-800">
                  <img
                    src={getStreamUrl(imageItems[slideshowIndex])}
                    alt={imageItems[slideshowIndex].name}
                    className="max-h-full max-w-full object-contain transition-opacity duration-300"
                  />

                  <div className="absolute inset-x-0 bottom-0 p-4 bg-gradient-to-t from-black/80 to-transparent flex items-center justify-between text-white text-xs">
                    <span className="font-mono truncate max-w-[260px]">
                      {imageItems[slideshowIndex].name} ({slideshowIndex + 1}/{imageItems.length}) • {formatBytes(imageItems[slideshowIndex].size)}
                    </span>

                    <div className="flex items-center gap-3">
                      <button
                        onClick={() => setSlideshowIndex((slideshowIndex - 1 + imageItems.length) % imageItems.length)}
                        className="p-1.5 rounded-full bg-white/20 hover:bg-white/30"
                      >
                        <ChevronLeft size={16} />
                      </button>
                      <button
                        onClick={() => setSlideshowPlaying(!slideshowPlaying)}
                        className="p-2 rounded-full bg-emerald-500 text-black font-bold hover:bg-emerald-400"
                      >
                        {slideshowPlaying ? <Pause size={14} /> : <Play size={14} />}
                      </button>
                      <button
                        onClick={() => setSlideshowIndex((slideshowIndex + 1) % imageItems.length)}
                        className="p-1.5 rounded-full bg-white/20 hover:bg-white/30"
                      >
                        <ChevronRight size={16} />
                      </button>
                    </div>
                  </div>
                </div>

                <div className="flex gap-2 overflow-x-auto pb-2">
                  {imageItems.map((img, idx) => (
                    <button
                      key={`${img.share_token}_${img.file_id}`}
                      onClick={() => setSlideshowIndex(idx)}
                      className={`relative w-20 h-14 rounded-lg overflow-hidden border-2 flex-shrink-0 transition-all ${
                        slideshowIndex === idx ? 'border-emerald-500 scale-105' : 'border-transparent opacity-60'
                      }`}
                    >
                      <img src={getStreamUrl(img)} alt="" className="w-full h-full object-cover" />
                    </button>
                  ))}
                </div>
              </div>
            )}
          </div>
        ) : activeMediaTab === 'audio' ? (
          <div className="space-y-4">
            {audioItems.length === 0 ? (
              <div className="py-12 border-2 border-dashed border-surface-200 dark:border-surface-800 rounded-xl text-center text-xs text-surface-500">
                No audio tracks in your active shares yet.
              </div>
            ) : (
              <div className="space-y-3">
                {/* Continuous Master Player */}
                <div className="p-4 rounded-xl border border-emerald-500/30 bg-emerald-500/5 flex flex-col sm:flex-row sm:items-center justify-between gap-3">
                  <div className="min-w-0">
                    <span className="text-[10px] uppercase font-mono text-emerald-600 dark:text-emerald-400 font-bold">
                      Now Playing ({activeAudioIndex + 1} / {audioItems.length})
                    </span>
                    <div className="font-bold text-sm truncate">{audioItems[activeAudioIndex]?.name}</div>
                  </div>
                  <audio
                    ref={audioRef}
                    controls
                    src={audioItems[activeAudioIndex] ? getStreamUrl(audioItems[activeAudioIndex]) : undefined}
                    onEnded={() => setActiveAudioIndex((i) => (i + 1) % audioItems.length)}
                    className="h-9 max-w-sm w-full"
                  />
                </div>

                <div className="space-y-2">
                  {audioItems.map((track, idx) => (
                    <button
                      key={`${track.share_token}_${track.file_id}`}
                      onClick={() => {
                        setActiveAudioIndex(idx);
                        setTimeout(() => audioRef.current?.play().catch(() => {}), 100);
                      }}
                      className={`w-full p-3 rounded-xl border text-left flex items-center justify-between gap-3 transition-colors ${
                        activeAudioIndex === idx
                          ? 'border-emerald-500 bg-emerald-500/10'
                          : 'border-surface-200 dark:border-surface-800 bg-surface-50 dark:bg-surface-950 hover:border-emerald-500/50'
                      }`}
                    >
                      <div className="flex items-center gap-2 truncate">
                        <Music size={15} className="text-emerald-500 shrink-0" />
                        <span className="font-medium text-xs truncate">{track.name}</span>
                      </div>
                      <span className="text-[11px] font-mono text-surface-500 shrink-0">{formatBytes(track.size)}</span>
                    </button>
                  ))}
                </div>
              </div>
            )}
          </div>
        ) : (
          <div className="space-y-4">
            {videoItems.length === 0 ? (
              <div className="py-12 border-2 border-dashed border-surface-200 dark:border-surface-800 rounded-xl text-center text-xs text-surface-500">
                No video files in your active shares yet.
              </div>
            ) : (
              <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
                {videoItems.map((vid) => (
                  <div
                    key={`${vid.share_token}_${vid.file_id}`}
                    className="rounded-xl border border-surface-200 dark:border-surface-800 bg-surface-50 dark:bg-surface-950 overflow-hidden space-y-2 p-3"
                  >
                    <video
                      controls
                      preload="metadata"
                      src={getStreamUrl(vid)}
                      className="w-full aspect-video bg-black rounded-lg"
                    />
                    <div className="flex justify-between items-center text-xs">
                      <span className="font-bold truncate">{vid.name}</span>
                      <a
                        href={getStreamUrl(vid, true)}
                        download={vid.name}
                        className="text-emerald-600 dark:text-emerald-400 font-medium shrink-0 ml-2"
                      >
                        Download ({formatBytes(vid.size)})
                      </a>
                    </div>
                  </div>
                ))}
              </div>
            )}
          </div>
        )}
      </div>
    </div>
  );
};
