import type { ReactNode } from 'react';

export interface SegmentedOption<T> {
  value: T;
  label: ReactNode;
  /** Fill when selected: the accent maroon unless the option is itself a status. */
  tone?: 'accent' | 'success' | 'error';
  /** Being saved: shows a spinner. */
  busy?: boolean;
}

interface SegmentedProps<T> {
  options: SegmentedOption<T>[];
  /** The selected value; null (or a value not in options) when nothing is chosen yet. */
  value: T | null;
  /** Called only when the choice changes. */
  onChange: (value: T) => void;
  label?: string;
  labelledBy?: string;
  /** Fill the width, with equal columns. */
  wide?: boolean;
  /** Compact, for table rows. */
  small?: boolean;
  /** On the dark sidebar. */
  onDark?: boolean;
  disabled?: boolean;
}

/**
 * One choice out of a few, as a row of toggle buttons. Each is a real button
 * with aria-pressed, so Tab reaches it and Space or Enter selects it.
 */
export function Segmented<T extends string | boolean>({
  options,
  value,
  onChange,
  label,
  labelledBy,
  wide = false,
  small = false,
  onDark = false,
  disabled = false,
}: SegmentedProps<T>) {
  const className = [
    'segmented',
    wide && 'segmented-wide',
    small && 'segmented-small',
    onDark && 'segmented-dark',
  ]
    .filter(Boolean)
    .join(' ');

  return (
    <div className={className} role="group" aria-label={label} aria-labelledby={labelledBy}>
      {options.map((o) => (
        <button
          key={String(o.value)}
          type="button"
          className={o.tone && o.tone !== 'accent' ? `segmented-${o.tone}` : undefined}
          aria-pressed={o.value === value}
          aria-busy={o.busy || undefined}
          disabled={disabled}
          onClick={() => o.value !== value && onChange(o.value)}
        >
          {o.busy && <span className="spinner" aria-hidden="true" />}
          {o.label}
        </button>
      ))}
    </div>
  );
}
