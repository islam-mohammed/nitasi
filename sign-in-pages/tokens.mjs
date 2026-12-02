// Turns the web app's design tokens (web/src/styles.css, the one place where a colour is written)
// into CSS variables for the sign-in pages: --nitasi-<name>, light on :root and dark on html.dark.
// The build appends the output to the pages' stylesheet, so the pages never hold a colour of their
// own. Usage: node tokens.mjs <styles.css>
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

/** The tokens the pages' own rules use (patch: globals.scss). The build stops if one is missing. */
export const NEEDED = ['ink', 'muted', 'line', 'field', 'primary', 'on-primary', 'soft', 'critical', 'critical-soft', 'warning', 'success', 'info', 'info-soft'];

export function tokens(css) {
  const media = css.indexOf('@media (prefers-color-scheme: dark)');
  if (media < 0) throw new Error('styles.css has no dark colours');
  const read = (text) => Object.fromEntries([...text.matchAll(/--color-([a-z-]+):[ \t]*(#[0-9a-fA-F]{6})[ \t]*;/g)].map((m) => [m[1], m[2].toLowerCase()]));
  const light = read(css.slice(0, media));
  const dark = read(css.slice(media));
  for (const name of NEEDED) {
    if (!(name in light)) throw new Error(`styles.css has no light colour "${name}"`);
    if (!(name in dark)) throw new Error(`styles.css has no dark colour "${name}"`);
  }
  return { light, dark };
}

export function render(css) {
  const { light, dark } = tokens(css);
  const block = (selector, values) => `${selector} {\n${Object.entries(values).map(([k, v]) => `  --nitasi-${k}: ${v};`).join('\n')}\n}\n`;
  return `\n/* Nitasi's design tokens, from web/src/styles.css. Written by sign-in-pages/tokens.mjs at build. */\n${block(':root', light)}${block('html.dark', dark)}`;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === resolve(process.argv[1])) {
  process.stdout.write(render(readFileSync(process.argv[2], 'utf8')));
}
