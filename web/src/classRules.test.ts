// @vitest-environment node
import { ESLint } from 'eslint';
import { describe, expect, it } from 'vitest';

/*
 * Proves that the lint check refuses what would break the Arabic layout, get round the design
 * tokens or put a control of a screen's own making beside the shadcn/ui components, and accepts
 * what follows all three. Without this, a change to the lint configuration could switch a rule
 * off unnoticed.
 */

const eslint = new ESLint();

// A screen, and a shared component: the rules about the parts of the interface tell them apart.
const screen = 'src/Planted.tsx';
const sharedComponent = 'src/components/ui/planted.tsx';

async function findingsIn(source: string, filePath: string) {
  const [result] = await eslint.lintText(`${source}\n`, { filePath });
  return result?.messages ?? [];
}

async function problemsWithSource(source: string, filePath = screen): Promise<string[]> {
  return (await findingsIn(source, filePath)).map((message) => message.ruleId ?? message.message);
}

const problemsWith = (classes: string) =>
  problemsWithSource(`export const Planted = () => <div className="${classes}" />;`);

const logical = 'better-tailwindcss/enforce-logical-properties';
const restricted = 'better-tailwindcss/no-restricted-classes';
const unknown = 'better-tailwindcss/no-unknown-classes';
const byHand = 'no-restricted-syntax';

describe('lint rules for the design', { timeout: 60_000 }, () => {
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
    expect(await problemsWith(physical)).toContain(logical);
  });

  it.each(['[margin-left:4px]', '[padding-right:1rem]', '[left:0]', 'md:[border-left-width:2px]'])(
    'refuses the hand-written property %s',
    async (physical) => {
      expect(await problemsWith(physical)).toContain(restricted);
    },
  );

  it.each([
    'bg-[#0f6e6f]',
    'text-[#fff]',
    'bg-[rgb(1,2,3)]',
    'text-[red]',
    '[color:red]',
    'p-[13px]',
    'md:ms-[7px]',
    'w-[320px]',
    'text-[17px]',
    'text-lg/[1.7]',
    'leading-[22px]',
    '!p-[3px]',
    'hover:bg-[#fff]/50',
  ])('refuses %s, a value written by hand', async (value) => {
    expect(await problemsWith(value)).toContain(restricted);
  });

  it.each([
    'bg-primary/80',
    'hover:bg-primary/90',
    'text-critical/90',
    'ring-primary/50',
    'bg-primary-hover/80',
    'dark:bg-critical-soft/20',
    'border-line/50',
  ])('refuses %s, a token made see-through, whose contrast nothing checks', async (seeThrough) => {
    expect(await problemsWith(seeThrough)).toContain(restricted);
  });

  it.each(['bg-muted', 'hover:bg-muted'])('refuses %s: muted is the colour of secondary text', async (muted) => {
    expect(await problemsWith(muted)).toContain(restricted);
  });

  it.each(['bg-red-500', 'text-white', 'bg-black', 'border-gray-200', 'text-teal-700', 'shell__name'])(
    'refuses %s, which is not a token or a Tailwind class',
    async (foreign) => {
      expect(await problemsWith(foreign)).toContain(unknown);
    },
  );

  it.each([
    ['a colour in a string', "export const brand = '#0F6E6F';"],
    ['a short colour in a string', "export const white = '#fff';"],
    ['a colour function', "export const shade = 'rgb(1 2 3)';"],
    ['a colour in a template', 'export const edge = (w: number) => `${w}px solid #123456`;'],
    ['a colour in an attribute', 'export const Planted = () => <svg fill="#0f6e6f" />;'],
    ['an inline style', 'export const Planted = () => <div style={{ margin: 7 }} />;'],
  ])('refuses %s', async (_what, source) => {
    expect(await problemsWithSource(source)).toContain(byHand);
  });

  // One element each, because classes that set the same property would contradict each other.
  it.each([
    'ms-4 me-auto ps-2 pe-2 inset-s-0 inset-e-4 float-start',
    'text-start border-s border-e-2 rounded-s-lg',
    'text-end rounded-se-md',
    'mx-auto px-6 py-12',
    'mt-2 mb-6 pt-1 top-0 w-full max-w-3xl min-h-11',
    'bg-canvas text-ink border-field outline-primary',
    'bg-surface text-muted border-line',
    'bg-primary text-on-primary',
    'hover:bg-soft hover:text-on-soft',
    'bg-critical-soft text-critical',
    'bg-warning-soft text-warning',
    'bg-success-soft text-success',
    'bg-info-soft text-info',
    'bg-ai-soft text-ai border-dashed',
    'bg-transparent border-current',
    'text-lg leading-body',
    'text-lg/7',
    'bg-primary text-on-primary hover:bg-primary-hover',
    'text-muted',
    'data-[state=open]:bg-soft',
  ])('accepts "%s"', async (accepted) => {
    expect(await problemsWith(accepted)).toEqual([]);
  });

  it('accepts text that only looks like a colour', async () => {
    const source = "export const links = ['#root', '#main-content', '#section'];";

    expect(await problemsWithSource(source)).toEqual([]);
  });
});

describe('lint rules for the parts of the interface', { timeout: 60_000 }, () => {
  const imports = 'no-restricted-imports';
  const planted = (markup: string) => `export const Planted = () => ${markup};`;

  it.each([
    ['button', '<button type="button">Save</button>'],
    ['input', '<input name="code" />'],
    ['textarea', '<textarea name="note" />'],
    ['select', '<select name="sex"><option>A</option></select>'],
    ['datalist', '<datalist id="codes" />'],
    ['label', '<label htmlFor="code">Code</label>'],
    ['fieldset', '<fieldset><legend>Address</legend></fieldset>'],
    ['dialog', '<dialog open />'],
    ['table', '<table><tbody><tr><td>1</td></tr></tbody></table>'],
    ['hr', '<hr />'],
    ['progress', '<progress value={1} max={3} />'],
    ['meter', '<meter value={1} max={3} />'],
    ['details', '<details><summary>More</summary></details>'],
    ['kbd', '<kbd>Enter</kbd>'],
  ])('refuses a %s that a screen writes itself, and names the component to use', async (element, markup) => {
    const said = (await findingsIn(planted(markup), screen)).map((finding) => finding.message);

    expect(said.filter((message) => message.startsWith(`A <${element}> that a screen writes itself`))).toHaveLength(1);
    expect(said.join('\n')).toContain('shadcn/ui component in src/components/ui');
  });

  it.each([
    ['a Base UI part', "import { Button } from '@base-ui/react/button';\nexport const Planted = () => <Button />;"],
    ['the whole of Base UI', "import * as BaseUi from '@base-ui/react';\nexport const parts = BaseUi;"],
    ['a Base UI helper', "import { useRender } from '@base-ui/react/use-render';\nexport const helper = useRender;"],
  ])('refuses %s in a screen', async (_what, source) => {
    expect(await problemsWithSource(source, screen)).toContain(imports);
  });

  it('accepts the shared components in a screen', async () => {
    const source = [
      "import { Alert, AlertDescription } from '@/components/ui/alert';",
      "import { Button } from '@/components/ui/button';",
      'export const Planted = () => (',
      '  <Alert variant="info">',
      '    <AlertDescription>Saved</AlertDescription>',
      '    <Button type="button">Close</Button>',
      '  </Alert>',
      ');',
    ].join('\n');

    expect(await problemsWithSource(source, screen)).toEqual([]);
  });

  it('accepts the structure of a page and its text as plain HTML', async () => {
    const markup =
      '<main><header><h1>Patients</h1></header><section><p>None yet</p><ul><li>One</li></ul></section></main>';

    expect(await problemsWithSource(planted(markup), screen)).toEqual([]);
  });

  it('accepts Base UI and the elements themselves inside a shared component', async () => {
    const source = [
      "import { Button as ButtonPrimitive } from '@base-ui/react/button';",
      'export const Button = () => <ButtonPrimitive />;',
      'export const Input = () => <input data-slot="input" />;',
      'export const Table = () => <table><tbody><tr><td /></tr></tbody></table>;',
    ].join('\n');

    expect(await problemsWithSource(source, sharedComponent)).toEqual([]);
  });

  it('still refuses a colour written by hand inside a shared component', async () => {
    expect(await problemsWithSource("export const brand = '#0F6E6F';", sharedComponent)).toContain(byHand);
  });
});
