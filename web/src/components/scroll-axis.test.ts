import { expect, it } from 'vitest';
import { scrollAxis } from './scroll-axis';

it('maps keyboard and scrollbar coordinates back to each other across a very tall folder', () => {
  const viewport = 840;
  const real = 80_000_000;
  const { height, logical, physical } = scrollAxis(real, viewport);
  expect(height).toBeLessThan(16_000_000);
  expect(logical(-300)).toBe(-300);
  expect(logical(height - viewport)).toBe(real - viewport);
  expect(logical(height - viewport + 90)).toBe(real - viewport + 90);
  for (const position of [0, 5, height / 3, height / 2, height - 1, height]) {
    expect(physical(logical(position))).toBeCloseTo(position, 5);
  }
});

it('leaves normal folders and short grids unchanged', () => {
  for (const height of [0, 480, 800, 9_000_000]) {
    const axis = scrollAxis(height, 800);
    expect(axis.height).toBe(height);
    expect(axis.physical(60)).toBe(60);
    expect(axis.logical(720)).toBe(720);
  }
});
