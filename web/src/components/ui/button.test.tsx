import { render, screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { Button } from './button';

describe('Button', () => {
  it('is a real button, at least 44 px to touch', () => {
    render(<Button type="button">Save</Button>);

    const button = screen.getByRole('button', { name: 'Save' });
    expect(button.tagName).toBe('BUTTON');
    expect(button).toHaveAttribute('type', 'button');
    expect(button).toHaveClass('min-h-11');
  });

  it('draws no focus ring of its own, so the one in styles.css shows', () => {
    render(<Button>Save</Button>);

    expect(screen.getByRole('button').className).not.toMatch(/outline-none|outline-hidden|focus-visible:ring/);
  });
});
