import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it } from 'vitest';
import { App } from './App';
import { languages, messagesFor } from './i18n';

describe('App', () => {
  it('opens in Arabic, right to left', () => {
    render(<App />);

    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('نِطاسي');
    expect(document.documentElement).toHaveAttribute('lang', 'ar');
    expect(document.documentElement).toHaveAttribute('dir', 'rtl');
  });

  it('switches to English, left to right, and back', async () => {
    const user = userEvent.setup();
    render(<App />);

    await user.click(screen.getByRole('button', { name: 'تغيير اللغة إلى الإنجليزية' }));

    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('Nitasi');
    expect(document.documentElement).toHaveAttribute('lang', 'en');
    expect(document.documentElement).toHaveAttribute('dir', 'ltr');

    await user.click(screen.getByRole('button', { name: 'Switch language to Arabic' }));

    expect(document.documentElement).toHaveAttribute('lang', 'ar');
    expect(document.documentElement).toHaveAttribute('dir', 'rtl');
  });
});

describe('messages', () => {
  it('has non-empty text for every key in every language', () => {
    for (const language of languages) {
      for (const [key, value] of Object.entries(messagesFor(language))) {
        expect(value.trim(), `${language}.${key}`).not.toBe('');
      }
    }
  });
});
