import { useEffect, useState, useSyncExternalStore } from 'react';
import type { MediaList } from '../api/media-list';
import { activeLens, setLensFocus } from '../lens/bridge';
import { PhotoViewer } from './PhotoViewer';

/** Follow the same sort and filters as the grid, including across page
 * boundaries. Keep the current photo visible while the next page loads. */
export function MediaViewer({ list, index, close, play }: {
  list: MediaList;
  index: number;
  close: (index: number) => void;
  play: (index: number, id: number) => void;
}) {
  const { items, offset, total, error } = useSyncExternalStore(list.subscribe, list.snapshot);
  const [at, setAt] = useState(index);
  const [last, setLast] = useState(() => items[index - offset]);
  const current = items[at - offset];
  if (current && current !== last) setLast(current);
  const tile = current ?? last;
  useEffect(() => {
    if (error) return;
    list.seek(at);
  }, [at, list, error]);

  const done = () => {
    close(at);
    setLensFocus(tile.id);
    requestAnimationFrame(() => {
      const view = activeLens()?.view;
      if (view) {
        view.reveal?.(tile.id);
        view.artOf?.(tile.id)?.closest<HTMLElement>('a,button,[tabindex]')?.focus({ preventScroll: true });
      }
    });
  };
  return <PhotoViewer
    photo={tile.media}
    canBack={at > 0}
    canNext={total !== null && at + 1 < total}
    failed={!!error}
    move={(by) => {
      if (error) list.retry();
      else if (current) setAt(at + by);
    }}
    close={done}
    play={() => { if (tile.media.video) play(at, tile.id); }}
  />;
}
