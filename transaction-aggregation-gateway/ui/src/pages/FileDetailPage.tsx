import { useCallback, useState } from 'react';
import { Link, useParams } from 'react-router';
import { ApiError, api } from '../api';
import { ProgressBar } from '../components/ProgressBar';
import { StateBadge } from '../components/StateBadge';
import { formatBytes, formatDateTime, formatDuration, formatNumber, formatRelative } from '../format';
import { isFinal, type FileDetails } from '../types';
import { usePolling } from '../usePolling';

/** Every 2 seconds until the file reaches a final state. */
const stillGoing = (file: FileDetails) => !isFinal(file.state);

interface Step {
  label: string;
  at: string | null;
  status: 'done' | 'current' | 'todo' | 'failed';
  note?: string;
}

function steps(file: FileDetails): Step[] {
  const outcome: Record<string, string> = {
    COMPLETED: 'Completed',
    FAILED: 'Failed',
    REJECTED: 'Rejected',
    CANCELLED: 'Cancelled',
  };
  const ended = isFinal(file.state);
  const bad = file.state === 'FAILED' || file.state === 'REJECTED' || file.state === 'CANCELLED';
  return [
    { label: 'Uploaded', at: file.receivedAt, status: 'done' },
    {
      label: 'Queued',
      at: file.receivedAt,
      status: file.state === 'QUEUED' ? 'current' : 'done',
      note: file.state === 'QUEUED' ? 'Waiting for the files before it' : undefined,
    },
    {
      label: 'Processing',
      at: file.startedAt,
      status: file.state === 'PROCESSING' ? 'current' : file.startedAt ? 'done' : 'todo',
      note:
        file.state === 'PROCESSING'
          ? `${formatNumber(file.recordsSent)} records sent`
          : file.startedAt && file.finishedAt
            ? `took ${formatDuration(file.startedAt, file.finishedAt)}`
            : undefined,
    },
    {
      label: ended ? (outcome[file.state] ?? file.state) : 'Done',
      at: file.finishedAt,
      status: ended ? (bad ? 'failed' : 'done') : 'todo',
    },
  ];
}

export function FileDetailPage() {
  const { fileId = '' } = useParams();
  const load = useCallback(() => api.file(fileId), [fileId]);
  const { data: file, error, refresh } = usePolling(load, 2000, stillGoing);
  const [cancelling, setCancelling] = useState(false);
  const [actionError, setActionError] = useState<string>();

  const cancel = async () => {
    if (!window.confirm('Cancel this file? Records already sent stay stored.')) return;
    setCancelling(true);
    setActionError(undefined);
    try {
      await api.cancel(fileId);
      refresh();
    } catch (reason) {
      setActionError(reason instanceof ApiError ? reason.message : String(reason));
    } finally {
      setCancelling(false);
    }
  };

  if (error?.status === 404) {
    return (
      <section className="empty">
        <h2>File not found</h2>
        <p className="muted">It doesn't exist, or it isn't one of yours.</p>
        <Link to="/files" className="button">
          Back to your files
        </Link>
      </section>
    );
  }

  if (!file) {
    return error ? <div className="alert alert-error">Couldn't load the file: {error.message}</div> : <p className="muted">Loading…</p>;
  }

  const ended = isFinal(file.state);
  const progressLabel =
    file.progress != null
      ? `${file.progress}% · ${formatNumber(file.recordsSent)} of ${formatNumber(file.expectedRecordCount)} records`
      : `${formatNumber(file.recordsSent)} records sent${file.recordsRead != null ? ` of ${formatNumber(file.recordsRead)}` : ''}`;

  return (
    <section>
      <Link to="/files" className="back">
        ← Files
      </Link>
      <div className="page-head">
        <div>
          <h1 className="file-title">
            {file.fileName ?? file.fileId} <StateBadge state={file.state} cancelRequested={file.cancelRequested} />
          </h1>
          <p className="muted mono">{file.fileId}</p>
        </div>
        <div className="head-actions">
          {file.badFileAvailable && (
            <a className="button" href={api.badRecordsUrl(file.fileId)} download>
              Download bad transactions
            </a>
          )}
          {!ended && (
            <button className="button button-danger" onClick={cancel} disabled={cancelling || file.cancelRequested}>
              {file.cancelRequested ? 'Cancelling…' : 'Cancel'}
            </button>
          )}
        </div>
      </div>

      {error && <div className="alert alert-warn">Lost touch with the server ({error.message}); retrying…</div>}
      {actionError && <div className="alert alert-error">{actionError}</div>}

      <div className="card">
        <ProgressBar percent={file.progress} state={file.state} label={progressLabel} />
        <ol className="steps">
          {steps(file).map((step) => (
            <li key={step.label} className={`step step-${step.status}`}>
              <span className="step-dot" aria-hidden="true" />
              <div>
                <strong>{step.label}</strong>
                <div className="muted small">
                  {step.at && step.status !== 'todo' ? formatDateTime(step.at) : ''}
                  {step.note && <span> · {step.note}</span>}
                </div>
              </div>
            </li>
          ))}
        </ol>
      </div>

      <div className="stats">
        <Stat label="Records sent" value={formatNumber(file.recordsSent)} />
        <Stat label="Stored" value={formatNumber(file.recordsCreated)} />
        <Stat label="Duplicates" value={formatNumber(file.recordsDuplicate)} hint="Already stored, skipped" />
        <Stat
          label="Bad records"
          value={file.badRecords != null ? formatNumber(file.badRecords) : ended ? '0' : '—'}
          tone={file.badRecords ? 'warn' : undefined}
          hint={file.badRecords ? 'In the bad-transactions file' : undefined}
        />
        <Stat label="Read" value={formatNumber(file.recordsRead)} hint={file.recordsRead == null ? 'Known once the file is read' : undefined} />
        <Stat label="Expected" value={formatNumber(file.expectedRecordCount)} />
      </div>

      {file.attempts > 0 && !ended && (
        <div className="alert alert-warn">
          Attempt {file.attempts} failed{file.lastError ? `: ${file.lastError}` : ''}. Retrying{' '}
          {file.nextAttemptAt ? formatRelative(file.nextAttemptAt) : 'soon'}, from the last checkpoint.
        </div>
      )}

      {file.errors.length > 0 && (
        <div className={`alert ${file.state === 'COMPLETED' ? 'alert-warn' : 'alert-error'}`}>
          <strong>{file.state === 'COMPLETED' ? 'Warnings' : 'Why'}</strong>
          <ul>
            {file.errors.map((message) => (
              <li key={message}>{message}</li>
            ))}
          </ul>
        </div>
      )}

      <dl className="details card">
        <dt>Size</dt>
        <dd>{formatBytes(file.sizeBytes)}</dd>
        <dt>Format</dt>
        <dd>{file.format ?? '—'}</dd>
        <dt>Source system</dt>
        <dd>{file.sourceSystem ?? '—'}</dd>
        <dt>Business date</dt>
        <dd>{file.businessDate ?? '—'}</dd>
        <dt>Uploaded</dt>
        <dd>{formatDateTime(file.receivedAt)}</dd>
        <dt>Last checkpoint</dt>
        <dd>{formatDateTime(file.checkpointedAt)}</dd>
        <dt>Finished</dt>
        <dd>{formatDateTime(file.finishedAt)}</dd>
      </dl>
    </section>
  );
}

function Stat({ label, value, hint, tone }: { label: string; value: string; hint?: string; tone?: 'warn' }) {
  return (
    <div className={`stat${tone ? ` stat-${tone}` : ''}`}>
      <span className="stat-label">{label}</span>
      <span className="stat-value">{value}</span>
      {hint && <span className="stat-hint">{hint}</span>}
    </div>
  );
}
