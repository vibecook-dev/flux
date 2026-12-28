import { useLayoutEffect, type RefObject } from 'react';
import { formatClock, formatCount } from '../api/format';
import type { MediaList } from '../api/media-list';
import { photoUrl } from '../api/photo-feed';
import type { Library } from '../api/types';
import { setAmbientFromHash } from '../app/ambient';
import { Link } from '../app/Link';
import { setQuery } from '../app/router';
import { Art } from '../components/Art';
import cards from '../components/Cards.module.css';
import { Icon } from '../components/Icon';
import { VirtualGrid, type CellArgs, type VirtualGridHandle } from '../components/VirtualGrid';
import { MEDIA_SORTS, SORT_LABELS } from '../lens/sections';
import { MediaPicker } from './MediaPicker';
import { FolderBrowser } from './VideoFolders';
import styles from './Library.module.css';

const labels = { ...SORT_LABELS, title: 'Name A–Z', '-title': 'Name Z–A' };

interface Props {
  grid: RefObject<VirtualGridHandle | null>;
  resume?: number;
  lib: Library;
  list: MediaList;
  state: ReturnType<MediaList['snapshot']>;
  query: URLSearchParams;
  pick: (id: string) => void;
  open: (id: number) => void;
}

export function MediaFolders({ grid, resume, lib, list, state, query, pick, open }: Props) {
  useLayoutEffect(() => {
    if (resume !== undefined) {
      const frame = requestAnimationFrame(() => grid.current?.focusIndex(resume));
      return () => cancelAnimationFrame(frame);
    }
  }, [grid, resume]);
  const { directory, total, items, offset } = state;
  const { media, show, sort, q, folder } = list.query;
  const folders = directory?.folders ?? [];
  const noun = media === 'photos' ? 'photo' : media === 'videos' ? 'video' : 'item';
  const label = (count: number) => `${formatCount(count)} ${noun}${count === 1 ? '' : 's'}`;
  const filtered = media !== 'all' || show !== 'all' || !!q;
  const href = (path: string) => {
    const params = new URLSearchParams(query);
    params.set('view', 'folders');
    params.delete('q');
    if (path) params.set('folder', path);
    else params.delete('folder');
    return `/library/${lib.id}?${params}`;
  };

  const renderCell = ({ index, width, tabIndex, deferImage, onKeyDown }: CellArgs) => {
    const item = items[index - offset];
    if (!item) return <div className={`skeleton ${styles.square}`} aria-hidden="true" />;
    const p = item.media;
    const props = {
      className: cards.card, tabIndex, onKeyDown, 'data-index': index,
      'data-photo': p.id, 'data-video': p.video?.item_id, 'aria-label': `${p.video ? 'Video' : 'Photo'}, ${item.title}`,
      onPointerEnter: () => setAmbientFromHash(p.blurhash ?? null),
    };
    const content = <>
      <div className={cards.frame}>
        <Art art={item.poster} width={width} aspect="poster" title={item.title} className={styles.square} deferImage={deferImage} />
        {p.video && <span className={styles.videoBadge}><Icon name="play" />{p.video.duration_ms ? formatClock(p.video.duration_ms) : 'Video'}</span>}
        {p.progress?.watched && <span className={cards.watched} title="Watched">✓</span>}
        {p.progress && !p.progress.watched && p.progress.duration_ms > 0 && (
          <span className={cards.progress}><span style={{ width: `${Math.min(100, 100 * p.progress.position_ms / p.progress.duration_ms)}%` }} /></span>
        )}
      </div>
      <span className={cards.title} title={p.name}>{p.name}</span>
      <span className={`edge ${cards.edge}`}>{p.available ? [item.year, p.format.toUpperCase()].join(' · ') : 'Offline'}</span>
    </>;
    return p.video ? (
      <Link {...props} to={`/item/${item.id}`}>{content}</Link>
    ) : (
      <a {...props} href={photoUrl(p, 'preview')} onClick={(e) => {
        if (e.metaKey || e.ctrlKey || e.shiftKey || e.altKey) return;
        e.preventDefault();
        open(item.id);
      }}>{content}</a>
    );
  };

  const title = directory?.at.name ?? (folder ? folder.split('/').at(-1) : lib.name);
  const count = (total ?? 0) + folders.reduce((sum, f) => sum + f.item_count, 0);
  const summary = total === null ? 'Loading…' : !folder ? label(count)
    : `${label(total)} here${folders.length ? ` · ${formatCount(folders.length)} ${folders.length === 1 ? 'folder' : 'folders'}` : ''}`;
  return (
    <FolderBrowser
      title={title}
      summary={summary}
      text={query.get('q') ?? ''}
      at={directory?.at ?? null}
      parents={directory?.parents ?? []}
      href={href}
      folders={folders}
      label={label}
      media={<div className={styles.mediaRow}>
        <MediaPicker media={media} pick={(m) => setQuery({ media: m === 'all' ? null : m })} />
      </div>}
      views={['Wall', 'Gallery', 'Timeline'].map((title) => (
        <button key={title} type="button" className={styles.chip} aria-pressed="false" onClick={() => pick(title.toLowerCase())}>{title}</button>
      ))}
      sort={sort}
      sorts={MEDIA_SORTS}
      labels={labels}
      onSort={(s) => setQuery({ sort: s === 'title' ? null : s, fsort: null })}
    >
      {state.error && total === null ? (
        <div className={styles.empty}>
          <p>Couldn’t open this folder.</p>
          {folder && <Link to={href('')}>Back to {lib.name}</Link>}
        </div>
      ) : total === 0 && !folders.length ? (
        <div className={styles.empty}>
          <p>{filtered ? 'Nothing here matches these filters.' : 'No photos or videos here yet.'}</p>
          {filtered && <button className="btn" onClick={() => setQuery({ q: null, show: null, media: null })}>Clear filters</button>}
        </div>
      ) : total ? (
        <div className={styles.gridWrap}>
          <VirtualGrid ref={grid} count={total} renderCell={renderCell} label={`${title} files`} minCellWidth={150} aspect={1} stickyOffset={80} onRange={list.visit} />
        </div>
      ) : null}
    </FolderBrowser>
  );
}
