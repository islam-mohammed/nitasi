import { render, screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { Card, CardContent, CardFooter, CardHeader } from './card';
import { Skeleton } from './skeleton';

describe('Card', () => {
  it('has a visible edge in the line colour, not a see-through ring', () => {
    render(
      <Card data-testid="card">
        <CardHeader>Header</CardHeader>
        <CardContent>Content</CardContent>
        <CardFooter>Footer</CardFooter>
      </Card>,
    );

    const card = screen.getByTestId('card');
    expect(card).toHaveClass('border', 'border-line', 'bg-surface');
    expect(card.className).not.toMatch(/ring-/);
    expect(screen.getByText('Footer')).toHaveClass('border-line');
  });
});

describe('Skeleton', () => {
  it('is hidden from assistive technology and stands still for those who ask for less motion', () => {
    render(<Skeleton data-testid="skeleton" />);

    const skeleton = screen.getByTestId('skeleton');
    expect(skeleton).toHaveAttribute('aria-hidden', 'true');
    expect(skeleton).toHaveClass('motion-reduce:animate-none');
  });
});
