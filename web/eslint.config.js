import js from '@eslint/js';
import tailwind from 'eslint-plugin-better-tailwindcss';
import reactHooks from 'eslint-plugin-react-hooks';
import globals from 'globals';
import tseslint from 'typescript-eslint';

// Classes about the top and bottom, and about width and height, mean the same in Arabic and in
// English, so the rule below leaves them alone. Left and right are the ones that must not be used.
const sameInBothDirections =
  '^(?:[^\\s]*:)?!?-?(?:pt|pb|mt|mb|top|bottom|h|w|min-h|min-w|max-h|max-w|size|border-t|border-b' +
  '|scroll-pt|scroll-pb|scroll-mt|scroll-mb)(?:-.*)?!?$';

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
    plugins: {
      'better-tailwindcss': tailwind,
    },
    settings: {
      'better-tailwindcss': { entryPoint: 'src/styles.css' },
    },
    rules: {
      // A misspelled class, two classes that contradict each other, or a class built from pieces
      // fails the check: Tailwind would silently produce nothing for it.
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
          ],
        },
      ],
    },
  },
);
