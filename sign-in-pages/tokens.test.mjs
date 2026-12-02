// node --test sign-in-pages
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { NEEDED, render, tokens } from './tokens.mjs';

const css = readFileSync(new URL('../web/src/styles.css', import.meta.url), 'utf8');

test('every token the pages use comes out, light and dark, with the web app\'s own values', () => {
  const out = render(css);
  const { light, dark } = tokens(css);
  for (const name of NEEDED) {
    assert.ok(out.slice(0, out.indexOf("html.dark")).includes(`--nitasi-${name}: ${light[name]};`), `light ${name}`);
    assert.ok(out.slice(out.indexOf("html.dark")).includes(`--nitasi-${name}: ${dark[name]};`), `dark ${name}`);
  }
  assert.notEqual(light.canvas, dark.canvas);
});

test('a missing token, or a missing dark theme, stops the build', () => {
  assert.throws(() => render(css.replace('--color-success:', '--color-fine:')), /no light colour "success"/);
  assert.throws(() => render(css.replace('--color-info-soft: #14284a', '--color-x: #14284a')), /no dark colour "info-soft"/);
  assert.throws(() => render('@theme { --color-ink: #000000; }'), /no dark colours/);
});
