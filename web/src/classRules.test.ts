// @vitest-environment node
import { ESLint } from 'eslint';
import { describe, expect, it } from 'vitest';

/*
 * Proves that the lint check refuses the classes that would break the Arabic layout, and accepts
 * the ones that work in both directions. Without this, a change to the lint configuration could
 * switch the rule off unnoticed.
 */

const eslint = new ESLint();

async function problemsWith(classes: string): Promise<string[]> {
  const source = `export const Planted = () => <div className="${classes}" />;\n`;
  const [result] = await eslint.lintText(source, { filePath: 'src/Planted.tsx' });
  return (result?.messages ?? []).map((message) => message.ruleId ?? message.message);
}

describe('Tailwind class rules', { timeout: 60_000 }, () => {
  it.each([
    'ml-4',
    'mr-auto',
    'pl-2',
    'pr-2',
    '-ml-2',
    'md:ml-4',
    'left-0',
    'right-4',
    'text-left',
    'text-right',
    'float-left',
    'border-l',
    'border-r-2',
    'rounded-l-lg',
    'rounded-tr-md',
  ])('refuses %s, which does not follow the reading direction', async (physical) => {
    expect(await problemsWith(physical)).toContain('better-tailwindcss/enforce-logical-properties');
  });

  it.each(['[margin-left:4px]', '[padding-right:1rem]', '[left:0]', 'md:[border-left-width:2px]'])(
    'refuses the hand-written property %s',
    async (physical) => {
      expect(await problemsWith(physical)).toContain('better-tailwindcss/no-restricted-classes');
    },
  );

  // One element each, because classes that set the same property would contradict each other.
  it.each([
    'ms-4 me-auto ps-2 pe-2 inset-s-0 inset-e-4 float-start',
    'text-start border-s border-e-2 rounded-s-lg',
    'text-end rounded-se-md',
    'mx-auto px-6 py-12',
    'mt-2 mb-6 pt-1 top-0 w-full max-w-3xl h-4',
    '[margin-inline-start:4px]',
  ])('accepts "%s", which follows the reading direction or does not depend on it', async (accepted) => {
    expect(await problemsWith(accepted)).toEqual([]);
  });

  it('refuses a class that Tailwind does not know', async () => {
    expect(await problemsWith('shell__name')).toContain('better-tailwindcss/no-unknown-classes');
  });
});
