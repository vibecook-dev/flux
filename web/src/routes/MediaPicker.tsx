import { PHOTO_FILTERS, type PhotoFilter } from '../api/types';
import styles from './Photos.module.css';

export function MediaPicker({ media, pick }: { media: PhotoFilter; pick: (value: PhotoFilter) => void }) {
  return (
    <div className={styles.filters} role="group" aria-label="Media type">
      {PHOTO_FILTERS.map((value) => (
        <button type="button" key={value} aria-pressed={media === value} onClick={() => pick(value)}>
          {value === 'all' ? 'All' : value === 'photos' ? 'Photos' : 'Videos'}
        </button>
      ))}
    </div>
  );
}
