import { useLayoutEffect, useRef, useState } from 'react';
import { formatBytes, formatClock } from '../api/format';
import { photoUrl, takenLabel } from '../api/photo-feed';
import type { Photo } from '../api/types';
import { Icon } from '../components/Icon';
import { resolveUrl } from '../config';
import styles from './Photos.module.css';

interface ViewerProps {
  play: () => void;
  photo: Photo;
  canBack: boolean;
  canNext: boolean;
  move: (by: -1 | 1) => void;
  close: () => void;
  failed: boolean;
}

export function PhotoViewer({ photo, play, canBack, canNext, move, close, failed }: ViewerProps) {
  const dialog = useRef<HTMLDialogElement>(null);
  const start = useRef<{ x: number; y: number } | null>(null);
  const [details, showDetails] = useState(false);
  const [decoded, setDecoded] = useState<number>();
  useLayoutEffect(() => {
    const el = dialog.current!;
    el.showModal();
    el.querySelector<HTMLButtonElement>('[aria-label="Close viewer"]')?.focus({ preventScroll: true });
    // Claim a horizontal swipe before the browser begins a native fling,
    // which can swallow the next tap. Leave zoomed panning to the browser.
    function swipe(e: TouchEvent) {
      const p = start.current;
      if (!p || !e.cancelable || e.touches.length !== 1) return;
      const dx = e.touches[0].clientX - p.x;
      const dy = e.touches[0].clientY - p.y;
      if (Math.abs(dx) > Math.max(8, Math.abs(dy))) e.preventDefault();
    }
    el.addEventListener('touchmove', swipe, { passive: false });
    return () => {
      el.removeEventListener('touchmove', swipe);
      el.close();
    };
  }, []);
  return (
    <dialog
      ref={dialog}
      className={styles.viewer}
      aria-label={photo.name}
      onLoadCapture={(e) => {
        // A provisional name alone needn't identify a real image. Wait
        // for the thumb or preview. The server rechecks the original.
        if (photo.metadata_pending && e.target instanceof HTMLImageElement) setDecoded(photo.id);
      }}
      onCancel={(e) => {
        e.preventDefault();
        close();
      }}
      onKeyDown={(e) => {
        if (e.key === 'ArrowLeft' || e.key === 'ArrowRight') e.preventDefault();
        if (e.key === 'ArrowLeft' && canBack) move(-1);
        if (e.key === 'ArrowRight' && canNext) move(1);
      }}
      onTouchStart={(e) => {
        start.current =
          e.touches.length === 1 && (e.target as Element).closest('[data-zoom="false"]')
            ? { x: e.touches[0].clientX, y: e.touches[0].clientY }
            : null;
      }}
      onTouchEnd={(e) => {
        if (!start.current) return;
        const dx = e.changedTouches[0].clientX - start.current.x;
        const dy = e.changedTouches[0].clientY - start.current.y;
        start.current = null;
        if (Math.abs(dx) > Math.max(56, 2 * Math.abs(dy))) {
          if (e.cancelable) e.preventDefault();
          if (dx < 0 && canNext) move(1);
          if (dx > 0 && canBack) move(-1);
        }
      }}
    >
      {photo.video ? (
        <button
          className={styles.clipPreview}
          type="button"
          aria-label={photo.available ? 'Play video' : 'Video offline'}
          data-zoom="false"
          onClick={() => {
            if (!photo.available || !photo.video) return;
            close();
            play();
          }}
        >
          {photo.video.art_url && <img alt="" src={resolveUrl(photo.video.art_url + '?w=1280')} />}
          <span>
            <Icon name="play" />
            {photo.available ? 'Play video' : 'Video offline'}
            {photo.video.duration_ms ? ' · ' + formatClock(photo.video.duration_ms) : ''}
          </span>
        </button>
      ) : (
        <Preview photo={photo} />
      )}
      <div className={styles.viewerBar}>
        <button type="button" aria-label="Close viewer" onClick={close}>
          <Icon name="close" />
        </button>
        <span aria-live="polite">{photo.name}</span>
        <button
          type="button"
          aria-label={photo.video ? 'Video details' : 'Photo details'}
          aria-pressed={details}
          onClick={() => showDetails(!details)}
        >
          <Icon name="info" />
        </button>
        {!photo.video && photo.available && (!photo.metadata_pending || decoded === photo.id) && (
          <a
            download={photo.name}
            href={photoUrl(photo, 'original')}
            aria-label="Download original"
            title="Download original with metadata"
          >
            <Icon name="install" />
          </a>
        )}
      </div>
      <button
        className={styles.prev}
        type="button"
        disabled={!canBack}
        onClick={() => move(-1)}
        aria-label="Previous item"
      >
        <Icon name="back" />
      </button>
      <button className={styles.next} type="button" disabled={!canNext} onClick={() => move(1)} aria-label="Next item">
        <Icon name="forward" />
      </button>
      {failed && (
        <p className={styles.retry} role="alert">
          Couldn’t load more items. Try again.
        </p>
      )}
      {details && (
        <div className={styles.details}>
          <strong>{takenLabel(photo.taken)}</strong>
          <div>
            {photo.metadata_pending
              ? 'File modified · Checking camera date…'
              : photo.video?.from_container
                ? 'Movie creation time · UTC'
                : photo.from_exif
                  ? 'Camera time'
                  : 'File modified · UTC'}
          </div>
          <div>
            {photo.format.toUpperCase()} ·{' '}
            {photo.width > 0 && photo.height > 0 && `${photo.width} × ${photo.height} · `} {formatBytes(photo.bytes)}
          </div>
        </div>
      )}
    </dialog>
  );
}

function Preview({ photo }: { photo: Photo }) {
  // Keep the focusable button mounted as we page through photos.
  const button = useRef<HTMLButtonElement>(null);
  const [zoomed, zoom] = useState<{ id: number; x: number; y: number; aspect: number } | null>(null);
  const drag = useRef<{ x: number; y: number; left: number; top: number; moved: boolean } | null>(null);
  const target = zoomed?.id === photo.id ? zoomed : null;
  if (zoomed && !target) zoom(null);
  useLayoutEffect(() => {
    const el = button.current!;
    if (!target) {
      el.scrollLeft = el.scrollTop = 0;
      return;
    }
    const center = () => {
      const w = el.clientWidth;
      const h = el.clientHeight;
      // Only allow panning over pixels. Letterboxing on a portrait shot
      // should never turn into a screen of blank space when zooming in.
      const width = Math.max(w, 2 * Math.min(w, h * target.aspect));
      const height = Math.max(h, 2 * Math.min(h, w / target.aspect));
      el.style.setProperty('--zoom-width', width + 'px');
      el.style.setProperty('--zoom-height', height + 'px');
      el.scrollLeft = width / 2 + (target.x - 1) * w;
      el.scrollTop = height / 2 + (target.y - 1) * h;
    };
    center();
    const resize = new ResizeObserver(center);
    resize.observe(el);
    return () => resize.disconnect();
  }, [target, photo.id]);

  return (
    <button
      ref={button}
      className={styles.preview}
      type="button"
      data-zoom={!!target}
      onPointerDown={(e) => {
        drag.current = null;
        if (!target || e.pointerType !== 'mouse' || e.button !== 0) return;
        const el = e.currentTarget;
        el.setPointerCapture(e.pointerId);
        drag.current = { x: e.clientX, y: e.clientY, left: el.scrollLeft, top: el.scrollTop, moved: false };
      }}
      onPointerMove={(e) => {
        const d = drag.current;
        if (!d || !e.currentTarget.hasPointerCapture(e.pointerId)) return;
        const dx = d.x - e.clientX;
        const dy = d.y - e.clientY;
        if (Math.abs(dx) + Math.abs(dy) > 4) d.moved = true;
        if (d.moved) {
          e.currentTarget.scrollLeft = d.left + dx;
          e.currentTarget.scrollTop = d.top + dy;
        }
      }}
      onPointerCancel={() => {
        drag.current = null;
      }}
      aria-label={target ? 'Zoom out' : 'Zoom in'}
      onClick={(e) => {
        if (e.detail && drag.current?.moved) return;
        const el = e.currentTarget;
        const img = el.querySelector('img');
        if (!img?.naturalHeight) return;
        const box = el.getBoundingClientRect();
        zoom(
          target
            ? null
            : {
                id: photo.id,
                aspect: img.naturalWidth / img.naturalHeight,
                x: e.detail ? (e.clientX - box.left) / box.width : 0.5,
                y: e.detail ? (e.clientY - box.top) / box.height : 0.5,
              },
        );
      }}
    >
      <Picture key={photo.id} photo={photo} />
    </button>
  );
}

function Picture({ photo }: { photo: Photo }) {
  const [status, setStatus] = useState<'loading' | 'ready' | 'failed'>('loading');
  const [thumbFailed, setThumbFailed] = useState(false);
  return (
    <>
      {status !== 'ready' && !thumbFailed && (
        <img
          alt={status === 'failed' ? photo.name : ''}
          src={photoUrl(photo, 'thumb')}
          onError={() => setThumbFailed(true)}
        />
      )}
      {status !== 'failed' && (
        <img
          alt={photo.name}
          decoding="async"
          fetchPriority="high"
          src={photoUrl(photo, 'preview')}
          onLoad={() => setStatus('ready')}
          onError={() => setStatus('failed')}
        />
      )}
      {status === 'failed' && (
        <span className={styles.previewError} role="status">
          {photo.available ? 'This preview is unavailable.' : 'The photo folder is offline.'}
          {!thumbFailed && ' Showing the thumbnail.'}
        </span>
      )}
    </>
  );
}
