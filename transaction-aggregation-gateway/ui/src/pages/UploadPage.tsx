import { useRef, useState, type DragEvent, type FormEvent } from 'react';
import { useNavigate } from 'react-router';
import { ApiError, upload } from '../api';
import { formatBytes } from '../format';

const ACCEPTED = ['.csv', '.jsonl'];

function accepted(file: File): boolean {
  return ACCEPTED.some((extension) => file.name.toLowerCase().endsWith(extension));
}

export function UploadPage() {
  const navigate = useNavigate();
  const input = useRef<HTMLInputElement>(null);
  const [file, setFile] = useState<File>();
  const [dragging, setDragging] = useState(false);
  const [sourceSystem, setSourceSystem] = useState('');
  const [businessDate, setBusinessDate] = useState('');
  const [expectedRecordCount, setExpectedRecordCount] = useState('');
  const [sent, setSent] = useState<number>();
  const [error, setError] = useState<ApiError>();

  const choose = (chosen: File | undefined) => {
    setError(undefined);
    if (chosen && !accepted(chosen)) {
      setFile(undefined);
      setError(new ApiError(400, `${chosen.name} isn't a CSV or JSON Lines file (.csv, .jsonl).`));
      return;
    }
    setFile(chosen);
  };

  const onDrop = (event: DragEvent) => {
    event.preventDefault();
    setDragging(false);
    choose(event.dataTransfer.files[0]);
  };

  const onSubmit = async (event: FormEvent) => {
    event.preventDefault();
    if (!file) return;
    setError(undefined);
    setSent(0);
    try {
      const created = await upload(file, { sourceSystem, businessDate, expectedRecordCount }, setSent);
      navigate(`/files/${encodeURIComponent(created.fileId)}`);
    } catch (reason) {
      setError(reason instanceof ApiError ? reason : new ApiError(0, String(reason)));
      setSent(undefined);
    }
  };

  const uploading = sent !== undefined;

  return (
    <section className="narrow">
      <div className="page-head">
        <div>
          <h1>Upload a file</h1>
          <p className="muted">
            A CSV or JSON Lines file of transactions. It's queued as soon as it's uploaded and processed in turn; you can
            follow it on its page.
          </p>
        </div>
      </div>

      <form onSubmit={onSubmit} className="card">
        <div
          className={`dropzone${dragging ? ' dropzone-active' : ''}${file ? ' dropzone-chosen' : ''}`}
          onDragOver={(event) => {
            event.preventDefault();
            setDragging(true);
          }}
          onDragLeave={() => setDragging(false)}
          onDrop={onDrop}
          onClick={() => input.current?.click()}
          role="button"
          tabIndex={0}
          onKeyDown={(event) => {
            if (event.key === 'Enter' || event.key === ' ') input.current?.click();
          }}
        >
          <input
            ref={input}
            type="file"
            accept={ACCEPTED.join(',')}
            hidden
            onChange={(event) => choose(event.target.files?.[0])}
          />
          {file ? (
            <>
              <strong>{file.name}</strong>
              <span className="muted">{formatBytes(file.size)} · click to choose another</span>
            </>
          ) : (
            <>
              <strong>Drop a file here, or click to choose one</strong>
              <span className="muted">.csv or .jsonl, up to 100 MB</span>
            </>
          )}
        </div>

        <div className="fields">
          <label>
            <span>
              Source system <span className="muted">(optional)</span>
            </span>
            <input
              value={sourceSystem}
              onChange={(event) => setSourceSystem(event.target.value)}
              placeholder="e.g. CORE_BANKING"
              maxLength={50}
            />
          </label>
          <label>
            <span>
              Business date <span className="muted">(optional)</span>
            </span>
            <input type="date" value={businessDate} onChange={(event) => setBusinessDate(event.target.value)} />
          </label>
          <label>
            <span>
              Expected records <span className="muted">(optional, shows progress in %)</span>
            </span>
            <input
              type="number"
              min={0}
              value={expectedRecordCount}
              onChange={(event) => setExpectedRecordCount(event.target.value)}
              placeholder="e.g. 33119"
            />
          </label>
        </div>

        {error && (
          <div className="alert alert-error">
            {error.message}
            {error.errors.length > 0 && (
              <ul>
                {error.errors.map((message) => (
                  <li key={message}>{message}</li>
                ))}
              </ul>
            )}
          </div>
        )}

        {uploading && (
          <div className="upload-progress">
            <div className="progress progress-processing" role="progressbar" aria-valuenow={Math.round(sent * 100)}>
              <div className="progress-fill" style={{ width: `${Math.round(sent * 100)}%` }} />
            </div>
            <span className="muted">{sent < 1 ? `Uploading… ${Math.round(sent * 100)}%` : 'Storing…'}</span>
          </div>
        )}

        <div className="actions">
          <button type="submit" className="button button-primary" disabled={!file || uploading}>
            {uploading ? 'Uploading…' : 'Upload'}
          </button>
        </div>
      </form>
    </section>
  );
}
