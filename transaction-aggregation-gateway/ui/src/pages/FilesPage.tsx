import { useCallback, useState } from 'react';
import { Link } from 'react-router';
import { api } from '../api';
import { ProgressBar } from '../components/ProgressBar';
import { StateBadge } from '../components/StateBadge';
import { formatBytes, formatDateTime, formatNumber, formatRelative } from '../format';
import { isFinal, type FilePage } from '../types';
import { usePolling } from '../usePolling';

const PAGE_SIZE = 20;

/** Refreshes every 5 seconds while a file on the page is still queued or processing. */
const anyActive = (page: FilePage) => page.files.some((file) => !isFinal(file.state));

export function FilesPage({ isAdmin }: { isAdmin: boolean }) {
  const [page, setPage] = useState(0);
  const load = useCallback(() => api.files(page, PAGE_SIZE), [page]);
  const { data, error } = usePolling(load, 5000, anyActive);

  return (
    <section>
      <div className="page-head">
        <div>
          <h1>{isAdmin ? 'All files' : 'Your files'}</h1>
          <p className="muted">
            {isAdmin ? 'Every uploaded file, newest first.' : 'Files you uploaded, newest first.'} Open one to follow it.
          </p>
        </div>
        <Link to="/upload" className="button button-primary">
          Upload a file
        </Link>
      </div>

      {error && <div className="alert alert-error">Couldn't load your files: {error.message}</div>}

      {data && data.totalElements === 0 && (
        <div className="empty">
          <h2>No files yet</h2>
          <p className="muted">Upload a CSV or JSON Lines file of transactions to see it processed here.</p>
          <Link to="/upload" className="button button-primary">
            Upload a file
          </Link>
        </div>
      )}

      {data && data.totalElements > 0 && (
        <>
          <div className="table-wrap">
            <table className="table">
              <thead>
                <tr>
                  <th>File</th>
                  <th className="num">Size</th>
                  <th>Status</th>
                  <th className="col-progress">Progress</th>
                  <th className="num">Records</th>
                  <th className="num">Bad</th>
                  <th>Uploaded</th>
                  {isAdmin && <th>By</th>}
                </tr>
              </thead>
              <tbody>
                {data.files.map((file) => (
                  <tr key={file.fileId}>
                    <td>
                      <Link to={`/files/${encodeURIComponent(file.fileId)}`} className="file-link">
                        {file.fileName ?? file.fileId}
                      </Link>
                    </td>
                    <td className="num muted">{formatBytes(file.sizeBytes)}</td>
                    <td>
                      <StateBadge state={file.state} />
                    </td>
                    <td className="col-progress">
                      <ProgressBar percent={file.progress} state={file.state} />
                    </td>
                    <td className="num">
                      {formatNumber(file.recordsSent)}
                      {file.expectedRecordCount != null && (
                        <span className="muted"> / {formatNumber(file.expectedRecordCount)}</span>
                      )}
                    </td>
                    <td className={`num${file.badRecords ? ' warn' : ''}`}>{formatNumber(file.badRecords)}</td>
                    <td title={formatDateTime(file.receivedAt)}>{formatRelative(file.receivedAt)}</td>
                    {isAdmin && <td className="muted mono">{file.submittedBy ?? '—'}</td>}
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          {data.totalPages > 1 && (
            <div className="pager">
              <button className="button" disabled={page === 0} onClick={() => setPage((p) => p - 1)}>
                Newer
              </button>
              <span className="muted">
                Page {data.page + 1} of {data.totalPages}
              </span>
              <button className="button" disabled={page + 1 >= data.totalPages} onClick={() => setPage((p) => p + 1)}>
                Older
              </button>
            </div>
          )}
        </>
      )}
    </section>
  );
}
