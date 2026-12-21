import type { FileState } from '../types';

const LABELS: Record<FileState, string> = {
  QUEUED: 'Queued',
  PROCESSING: 'Processing',
  COMPLETED: 'Completed',
  REJECTED: 'Rejected',
  FAILED: 'Failed',
  CANCELLED: 'Cancelled',
};

export function StateBadge({ state, cancelRequested = false }: { state: FileState; cancelRequested?: boolean }) {
  return (
    <span className={`badge badge-${state.toLowerCase()}`}>
      {state === 'PROCESSING' && <span className="pulse" aria-hidden="true" />}
      {cancelRequested && state === 'PROCESSING' ? 'Cancelling' : LABELS[state]}
    </span>
  );
}
