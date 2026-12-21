import type { FileState } from '../types';

interface Props {
  /** Percent done, or null when the total isn't known (then it shows activity rather than an amount). */
  percent: number | null;
  state: FileState;
  label?: string;
}

export function ProgressBar({ percent, state, label }: Props) {
  const known = percent != null;
  const active = state === 'PROCESSING' || state === 'QUEUED';
  return (
    <div className="progress-wrap">
      <div
        className={`progress progress-${state.toLowerCase()}${!known && active ? ' progress-indeterminate' : ''}`}
        role="progressbar"
        aria-valuemin={0}
        aria-valuemax={100}
        aria-valuenow={known ? percent : undefined}
        aria-label={label ?? 'Progress'}
      >
        <div className="progress-fill" style={{ width: known ? `${percent}%` : active ? undefined : '100%' }} />
      </div>
      {label && <span className="progress-label">{label}</span>}
    </div>
  );
}
