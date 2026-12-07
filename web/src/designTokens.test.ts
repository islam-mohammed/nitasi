// @vitest-environment node
import { readdirSync, readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';

/*
 * Guards the design tokens in styles.css: every colour has a light and a dark value, every pair
 * that carries text can be read in both, and no other file in src/ writes CSS of its own.
 */

const css = readFileSync('src/styles.css', 'utf8').replace(/\/\*[\s\S]*?\*\//g, '');

/** The text inside the braces that follow [opening], including any nested braces. */
function block(opening: string): string {
  const start = css.indexOf('{', css.indexOf(opening));
  expect(css.indexOf(opening), `"${opening}" is missing from styles.css`).toBeGreaterThanOrEqual(0);
  let depth = 0;
  for (let i = start; i < css.length; i++) {
    if (css[i] === '{') depth++;
    if (css[i] === '}' && --depth === 0) return css.slice(start + 1, i);
  }
  throw new Error(`"${opening}" is not closed`);
}

function coloursIn(text: string): Record<string, string> {
  return Object.fromEntries(
    [...text.matchAll(/--color-([a-z-]+):\s*(#[0-9a-f]{6})\s*;/g)].map(([, name, hex]) => [name!, hex!]),
  );
}

const light = coloursIn(block('@theme static'));
const dark = coloursIn(block('@media (prefers-color-scheme: dark)'));

/** Relative luminance and contrast ratio, as WCAG 2 defines them. */
function luminance(hex: string): number {
  const [r, g, b] = [1, 3, 5].map((i) => {
    const channel = parseInt(hex.slice(i, i + 2), 16) / 255;
    return channel <= 0.04045 ? channel / 12.92 : ((channel + 0.055) / 1.055) ** 2.4;
  });
  return 0.2126 * r! + 0.7152 * g! + 0.0722 * b!;
}

function contrast(a: string, b: string): number {
  const [high, low] = [luminance(a), luminance(b)].sort((x, y) => y - x);
  return (high! + 0.05) / (low! + 0.05);
}

const states = ['critical', 'warning', 'success', 'info', 'ai'];

/** Text must reach 4.5 against its background; the edge of a control and the focus ring, 3. */
const pairs: [string, string, number][] = [
  ['ink', 'canvas', 4.5],
  ['ink', 'surface', 4.5],
  ['muted', 'canvas', 4.5],
  ['muted', 'surface', 4.5],
  ['primary', 'canvas', 4.5],
  ['primary', 'surface', 4.5],
  ['on-primary', 'primary', 4.5],
  ['on-primary', 'primary-hover', 4.5],
  ['on-soft', 'soft', 4.5],
  ...states.flatMap((state): [string, string, number][] => [
    [state, `${state}-soft`, 4.5],
    [state, 'surface', 4.5],
    ['ink', `${state}-soft`, 4.5],
  ]),
  ['field', 'surface', 3],
  ['field', 'canvas', 3],
  ['primary', 'soft', 3],
];

describe('design tokens', () => {
  it('give every colour a light and a dark value', () => {
    expect(Object.keys(light).length).toBeGreaterThanOrEqual(20);
    expect(Object.keys(dark).sort()).toEqual(Object.keys(light).sort());
  });

  describe.each([
    ['light', light],
    ['dark', dark],
  ])('in the %s theme', (_theme, colours) => {
    it.each(pairs)('%s can be read on %s (at least %s to 1)', (front, back, minimum) => {
      expect(colours[front], front).toBeDefined();
      expect(colours[back], back).toBeDefined();
      expect(contrast(colours[front]!, colours[back]!)).toBeGreaterThanOrEqual(minimum);
    });
  });

  it('are the only place where a colour is written', () => {
    const outsideTheTokens = css
      .replace(block('@theme static'), '')
      .replace(block('@media (prefers-color-scheme: dark)'), '');

    expect(outsideTheTokens).not.toMatch(/#[0-9a-fA-F]{3,8}\b|\b(?:rgba?|hsla?|hwb|oklab|oklch|lab|lch)\(/);
  });

  it('are in the only style sheet, so that no screen brings its own', () => {
    const styleSheets = readdirSync('src', { recursive: true, encoding: 'utf8' }).filter((file) =>
      /\.(css|scss|sass|less)$/.test(file),
    );

    expect(styleSheets).toEqual(['styles.css']);
  });
});
