import { render, screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { Alert, AlertDescription, AlertTitle } from './alert';

describe('Alert', () => {
  it('interrupts a screen reader only when critical', () => {
    render(
      <>
        <Alert variant="critical">
          <AlertTitle>critical</AlertTitle>
        </Alert>
        <Alert variant="info">
          <AlertTitle>info</AlertTitle>
        </Alert>
        <Alert>
          <AlertTitle>plain</AlertTitle>
        </Alert>
      </>,
    );

    expect(screen.getByRole('alert')).toHaveTextContent('critical');
    expect(screen.getAllByRole('status').map((notice) => notice.textContent)).toEqual(['info', 'plain']);
  });

  it.each(['info', 'success', 'warning', 'critical'] as const)(
    'colours a %s notice with its status pair and an accent on the reading-start edge',
    (variant) => {
      render(
        <Alert variant={variant}>
          <AlertDescription>text</AlertDescription>
        </Alert>,
      );

      const notice = screen.getByText('text').parentElement!;
      expect(notice).toHaveClass(`bg-${variant}-soft`, `text-${variant}`, `border-s-${variant}`);
    },
  );
});
