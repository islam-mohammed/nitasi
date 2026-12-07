// @vitest-environment node
import { readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';
import { componentFiles, convert, convertClass } from './shadcn-tokens';

describe('shadcn-tokens', () => {
  it.each([
    ['bg-background', 'bg-canvas'],
    ['text-foreground', 'text-ink'],
    ['bg-card', 'bg-surface'],
    ['text-card-foreground', 'text-ink'],
    ['bg-popover', 'bg-surface'],
    ['text-popover-foreground', 'text-ink'],
    ['bg-primary', 'bg-primary'],
    ['text-primary-foreground', 'text-on-primary'],
    ['bg-secondary', 'bg-soft'],
    ['text-secondary-foreground', 'text-on-soft'],
    ['focus:bg-accent', 'focus:bg-soft'],
    ['data-open:text-accent-foreground', 'data-open:text-on-soft'],
    ['text-muted-foreground', 'text-muted'],
    ['hover:bg-muted', 'hover:bg-canvas'],
    ['border-border', 'border-line'],
    ['border-input', 'border-field'],
    ['text-destructive', 'text-critical'],
    ['aria-invalid:border-destructive', 'aria-invalid:border-critical'],
    ['bg-destructive/10', 'bg-critical/10'],
    ['ring-foreground/10', 'ring-ink/10'],
    ['[&_svg]:text-muted-foreground', '[&_svg]:text-muted'],
  ])('renames %s to %s', (theirs, ours) => {
    expect(convertClass(theirs)).toBe(ours);
  });

  it.each([
    'dark:bg-input/30',
    'dark:aria-invalid:ring-destructive/40',
    'outline-none',
    'outline-hidden',
    'focus-visible:ring-3',
    'focus-visible:ring-ring/50',
    'focus-visible:border-ring',
    'ring-ring/50',
  ])('removes %s: dark mode and the focus ring are the tokens\' and styles.css\'s', (shadcnOnly) => {
    expect(convertClass(shadcnOnly)).toBeNull();
  });

  it.each([
    'text-muted',
    'text-on-primary',
    'hover:bg-primary-hover',
    'bg-critical-soft',
    'ms-2',
    'rtl:rotate-180',
    "[&_svg:not([class*='size-'])]:size-4",
    'text-sm',
    'border',
  ])('leaves %s alone', (ours) => {
    expect(convertClass(ours)).toBe(ours);
  });

  it('converts the class lists of a file and nothing else', () => {
    const before = [
      'import { cn } from "cn"',
      'const v = cva("inline-flex outline-none focus-visible:ring-3 bg-background", {',
      "  variants: { variant: { default: 'bg-primary text-primary-foreground dark:bg-input/30' } },",
      '})',
      'const label = "foreground"',
    ].join('\n');

    expect(convert(before)).toBe(
      [
        'import { cn } from "cn"',
        'const v = cva("inline-flex bg-canvas", {',
        "  variants: { variant: { default: 'bg-primary text-on-primary' } },",
        '})',
        'const label = "foreground"',
      ].join('\n'),
    );
  });

  it('changes nothing the second time', () => {
    const once = convert('const v = "bg-card text-muted-foreground hover:bg-muted dark:bg-input/30"');

    expect(convert(once)).toBe(once);
  });

  it.each(componentFiles())('has already been run on %s', (file) => {
    const source = readFileSync(file, 'utf8');

    expect(convert(source), 'run: node scripts/shadcn-tokens.ts').toBe(source);
  });
});
