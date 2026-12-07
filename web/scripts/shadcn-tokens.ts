// Brings a component that shadcn's tool has just copied into src/components/ui to Nitasi's design
// tokens. It renames shadcn's colours to ours, and removes shadcn's dark-mode corrections and its
// focus ring: our tokens change with the device by themselves, and styles.css draws one focus ring
// for every control. What it cannot settle (values in brackets, see-through colours, sizes) is left
// for lint to point out and for a person to fix.
//
// Usage, in web/: node scripts/shadcn-tokens.ts [file ...]   (no file: every file in src/components/ui)
import { readdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

/** shadcn's colour names and ours, longest first so that card-foreground is not read as card. */
const renames: [string, string][] = [
  ['card-foreground', 'ink'],
  ['popover-foreground', 'ink'],
  ['primary-foreground', 'on-primary'],
  ['secondary-foreground', 'on-soft'],
  ['accent-foreground', 'on-soft'],
  ['muted-foreground', 'muted'],
  ['background', 'canvas'],
  ['foreground', 'ink'],
  ['card', 'surface'],
  ['popover', 'surface'],
  ['secondary', 'soft'],
  ['accent', 'soft'],
  ['border', 'line'],
  ['input', 'field'],
  ['destructive', 'critical'],
  ['ring', 'primary'],
];

/** Utilities that take a colour. */
const colourUtility = '(?:bg|text|border(?:-[xyseb]|-t)?|ring|ring-offset|inset-ring|outline|fill|stroke|divide|decoration|shadow|caret|placeholder|from|via|to)';

/** The variants of a class and its utility: "hover:bg-card" is "hover:" and "bg-card". */
function split(token: string): [string, string] {
  let depth = 0;
  let last = -1;
  for (let i = 0; i < token.length; i++) {
    if (token[i] === '[' || token[i] === '(') depth++;
    else if (token[i] === ']' || token[i] === ')') depth--;
    else if (token[i] === ':' && depth === 0) last = i;
  }
  return [token.slice(0, last + 1), token.slice(last + 1)];
}

function variantsOf(prefix: string): string[] {
  return prefix.split(':').filter(Boolean);
}

/** The class as it should be here, or null when it is to go. */
export function convertClass(token: string): string | null {
  const [prefix, utility] = split(token);
  const variants = variantsOf(prefix);

  // Dark mode follows the device through the tokens; shadcn's corrections are for its own palette.
  if (variants.includes('dark')) return null;
  // One focus ring for every control, drawn by styles.css.
  if (utility === 'outline-none' || utility === 'outline-hidden') return null;
  if (variants.includes('focus-visible') && /^!?(?:ring|border|outline)(?:-|$)/.test(utility)) return null;
  if (/^!?ring-ring(?:\/|$)/.test(utility)) return null;

  // Here muted is a text colour; shadcn's muted is a quiet fill.
  if (/^!?bg-muted(?:\/[^\s]*)?!?$/.test(utility)) return prefix + utility.replace('bg-muted', 'bg-canvas');

  for (const [theirs, ours] of renames) {
    const match = new RegExp(`^(!?-?${colourUtility})-${theirs}((?:/[^\\s]*)?!?)$`).exec(utility);
    if (match) return `${prefix}${match[1]}-${ours}${match[2]}`;
  }
  return token;
}

/** Every class list in a source file, converted. Text outside quotes is left as it is. */
export function convert(source: string): string {
  return source.replace(/"((?:[^"\\\n]|\\.)*)"|'((?:[^'\\\n]|\\.)*)'|`([^`$]*)`/g, (whole, double, single, back) => {
    const text: string = double ?? single ?? back ?? '';
    const tokens = text.split(/\s+/).filter(Boolean);
    const converted = tokens.map(convertClass).filter((token): token is string => token !== null);
    if (converted.length === tokens.length && converted.every((token, i) => token === tokens[i])) return whole;
    const quote = whole[0]!;
    return `${quote}${converted.join(' ')}${quote}`;
  });
}

export const componentsFolder = 'src/components/ui';

export function componentFiles(): string[] {
  return readdirSync(componentsFolder)
    .filter((file) => file.endsWith('.tsx') || file.endsWith('.ts'))
    .map((file) => join(componentsFolder, file));
}

if (process.argv[1] && fileURLToPath(import.meta.url) === resolve(process.argv[1])) {
  const files = process.argv.length > 2 ? process.argv.slice(2) : componentFiles();
  for (const file of files) {
    const before = readFileSync(file, 'utf8');
    const after = convert(before);
    if (after !== before) {
      writeFileSync(file, after);
      process.stdout.write(`converted ${file}\n`);
    }
  }
  process.stdout.write('Now run npm run lint and fix what it still refuses.\n');
}
