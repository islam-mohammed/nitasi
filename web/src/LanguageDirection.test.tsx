import { render, screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { LanguageDirection } from './App';
import { useDirection } from '@/components/ui/direction';

function ShowDirection() {
  return <span data-testid="direction">{useDirection()}</span>;
}

describe('LanguageDirection', () => {
  it('tells the shared components that Arabic reads right to left', () => {
    render(
      <LanguageDirection language="ar">
        <ShowDirection />
      </LanguageDirection>,
    );

    expect(screen.getByTestId('direction')).toHaveTextContent('rtl');
  });

  it('tells the shared components that English reads left to right', () => {
    render(
      <LanguageDirection language="en">
        <ShowDirection />
      </LanguageDirection>,
    );

    expect(screen.getByTestId('direction')).toHaveTextContent('ltr');
  });
});
