// Stay below the browser's maximum element size, even for a million
// photos in a single directory. The space outside the grid (breadcrumbs,
// the folder list and footer) must stay in ordinary CSS pixels.
const MAX_HEIGHT = 12_000_000;

export function scrollAxis(content: number, viewport: number) {
  const height = Math.min(content, MAX_HEIGHT);
  const extra = content - height;
  const fraction = (y: number, size: number) => Math.min(1, Math.max(0, y / Math.max(1, size - viewport)));
  return {
    height,
    logical: (y: number) => y + extra * fraction(y, height),
    physical: (y: number) => y - extra * fraction(y, content),
  };
}
