// @vitest-environment node
import { cn } from 'cn';
import { describe, expect, it } from 'vitest';

/*
 * The shared components join their own classes with the ones a screen passes in, through cn, so
 * that the screen's class wins. cn has to know our token names to do that: when it does not, both
 * classes stay and the result depends on the order of the CSS, not on the screen.
 */
describe('cn with our tokens', () => {
  it.each([
    [['text-muted', 'text-ink'], 'text-ink'],
    [['bg-surface', 'bg-soft'], 'bg-soft'],
    [['bg-primary', 'bg-primary-hover'], 'bg-primary-hover'],
    [['border-line', 'border-field'], 'border-field'],
    [['bg-critical-soft', 'bg-info-soft'], 'bg-info-soft'],
    [['text-on-primary', 'text-on-soft'], 'text-on-soft'],
    [['min-h-11', 'min-h-12'], 'min-h-12'],
  ])('lets the later colour or size win: %j', (classes, result) => {
    expect(cn(...classes)).toBe(result);
  });

  it.each([
    [['text-sm', 'text-ink'], 'text-sm text-ink'],
    [['text-critical', 'text-xs'], 'text-critical text-xs'],
    [['border', 'border-line'], 'border border-line'],
    [['ms-2', 'ps-2'], 'ms-2 ps-2'],
  ])('keeps classes that set different things: %j', (classes, result) => {
    expect(cn(...classes)).toBe(result);
  });
});
