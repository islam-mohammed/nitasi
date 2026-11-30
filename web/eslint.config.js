import js from '@eslint/js';
import tailwind from 'eslint-plugin-better-tailwindcss';
import reactHooks from 'eslint-plugin-react-hooks';
import globals from 'globals';
import tseslint from 'typescript-eslint';

// Classes about the top and bottom, and about width and height, mean the same in Arabic and in
// English, so the logical-properties rule leaves them alone. Left and right must not be used.
const sameInBothDirections =
  '^(?:[^\\s]*:)?!?-?(?:pt|pb|mt|mb|top|bottom|h|w|min-h|min-w|max-h|max-w|size|border-t|border-b' +
  '|scroll-pt|scroll-pb|scroll-mt|scroll-mb)(?:-.*)?!?$';

// Colours, spacing and font sizes come from the tokens in src/styles.css. These refuse the ways
// of writing them by hand.
const byHand = 'Use a token from src/styles.css. If none fits, add one there.';

const colour = '#(?:[0-9a-fA-F]{8}|[0-9a-fA-F]{6}|[0-9a-fA-F]{3,4})(?![0-9a-zA-Z_-])';
const colourFunction = '(?:rgba?|hsla?|hwb|oklab|oklch|lab|lch)\\(';

export default tseslint.config(
  { ignores: ['dist', 'coverage'] },
  {
    files: ['**/*.{ts,tsx}'],
    extends: [js.configs.recommended, ...tseslint.configs.recommended],
    languageOptions: {
      ecmaVersion: 2023,
      globals: globals.browser,
    },
    plugins: {
      'react-hooks': reactHooks,
    },
    rules: {
      'react-hooks/rules-of-hooks': 'error',
      'react-hooks/exhaustive-deps': 'error',
    },
  },
  {
    files: ['src/**/*.{ts,tsx}'],
    // Tests quote wrong classes and colours on purpose. What they lint is passed in as text.
    ignores: ['src/**/*.test.{ts,tsx}'],
    plugins: {
      'better-tailwindcss': tailwind,
    },
    settings: {
      'better-tailwindcss': { entryPoint: 'src/styles.css' },
    },
    rules: {
      // A misspelled class, two classes that contradict each other, or a class built from pieces
      // fails the check: Tailwind would silently produce nothing for it. A colour that is not a
      // token, such as bg-red-500, is an unknown class.
      ...tailwind.configs['correctness-error'].rules,
      // Arabic reads right to left: ms- not ml-, pe- not pr-, text-start not text-left.
      'better-tailwindcss/enforce-logical-properties': ['error', { ignore: [sameInBothDirections] }],
      'better-tailwindcss/no-restricted-classes': [
        'error',
        {
          restrict: [
            {
              pattern: '\\[(?:[a-z-]*-)?(?:left|right)(?:-[a-z-]*)?:',
              message: 'A left or right property breaks the Arabic layout. Use a logical class or property.',
            },
            {
              // A value in square brackets after the last variant: p-[13px], text-[#fff],
              // text-lg/[1.7], [color:red]. Brackets in a variant, such as data-[open]:, are fine.
              pattern: '^(?:[^\\s]*:)?!?-?[^:\\s]*\\[[^\\]]*\\]!?(?:/[^:\\s]*)?!?$',
              message: `A value written by hand. ${byHand}`,
            },
          ],
        },
      ],
      'no-restricted-syntax': [
        'error',
        {
          selector: `Literal[value=/${colour}|${colourFunction}/]`,
          message: `A colour written by hand. ${byHand}`,
        },
        {
          selector: `TemplateElement[value.raw=/${colour}|${colourFunction}/]`,
          message: `A colour written by hand. ${byHand}`,
        },
        {
          selector: "JSXAttribute[name.name='style']",
          message: `An inline style gets round the tokens. Use classes. ${byHand}`,
        },
      ],
    },
  },
);
