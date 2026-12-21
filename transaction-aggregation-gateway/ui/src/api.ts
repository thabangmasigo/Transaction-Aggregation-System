import type { FileDetails, FilePage, Me } from './types';

// Calls the gateway, which holds the user's session: the browser only sends its session cookie. Changes carry the
// CSRF token the gateway put in the XSRF-TOKEN cookie. A 401 means the session ended: back to the login.

export const LOGIN_URL = '/oauth2/authorization/keycloak';

export class ApiError extends Error {
  readonly status: number;
  readonly errors: string[];

  constructor(status: number, message: string, errors: string[] = []) {
    super(message);
    this.status = status;
    this.errors = errors;
  }
}

export function csrfToken(): string {
  const match = document.cookie.match(/(?:^|;\s*)XSRF-TOKEN=([^;]*)/);
  return match?.[1] ? decodeURIComponent(match[1]) : '';
}

function signIn(): never {
  window.location.assign(LOGIN_URL);
  throw new ApiError(401, 'Signing in again…');
}

async function problem(response: Response): Promise<ApiError> {
  try {
    const body = (await response.json()) as { detail?: string; title?: string; errors?: string[] };
    return new ApiError(response.status, body.detail ?? body.title ?? response.statusText, body.errors ?? []);
  } catch {
    return new ApiError(response.status, response.statusText || `Request failed (${response.status})`);
  }
}

async function request<T>(path: string, init: RequestInit = {}): Promise<T> {
  const method = init.method ?? 'GET';
  const headers = new Headers(init.headers);
  headers.set('Accept', 'application/json');
  if (method !== 'GET') {
    headers.set('X-XSRF-TOKEN', csrfToken());
  }
  const response = await fetch(path, { ...init, headers, credentials: 'same-origin' });
  if (response.status === 401) {
    signIn();
  }
  if (!response.ok) {
    throw await problem(response);
  }
  return (await response.json()) as T;
}

export const api = {
  me: () => request<Me>('/api/me'),
  files: (page: number, size = 20) => request<FilePage>(`/api/v1/files?page=${page}&size=${size}`),
  file: (fileId: string) => request<FileDetails>(`/api/v1/files/${encodeURIComponent(fileId)}`),
  cancel: (fileId: string) =>
    request<FileDetails>(`/api/v1/files/${encodeURIComponent(fileId)}/cancel`, { method: 'POST' }),
  badRecordsUrl: (fileId: string) => `/api/v1/files/${encodeURIComponent(fileId)}/bad-records`,
  // Ends the gateway session; the answer says where to end the Keycloak one.
  signOut: () => request<{ location: string }>('/logout', { method: 'POST' }),
};

export interface UploadFields {
  sourceSystem?: string;
  businessDate?: string;
  expectedRecordCount?: string;
}

/**
 * Uploads a file, reporting how much has been sent (fetch can't report upload progress, so this uses XHR).
 */
export function upload(file: File, fields: UploadFields, onProgress: (fraction: number) => void): Promise<FileDetails> {
  const form = new FormData();
  form.append('file', file);
  for (const [name, value] of Object.entries(fields)) {
    if (value) {
      form.append(name, value);
    }
  }
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    xhr.open('POST', '/api/v1/files');
    xhr.setRequestHeader('Accept', 'application/json');
    xhr.setRequestHeader('X-XSRF-TOKEN', csrfToken());
    xhr.upload.onprogress = (event) => {
      if (event.lengthComputable) {
        onProgress(event.loaded / event.total);
      }
    };
    xhr.onload = () => {
      if (xhr.status === 401) {
        signIn();
      }
      let body: { detail?: string; title?: string; errors?: string[] } & Partial<FileDetails> = {};
      try {
        body = JSON.parse(xhr.responseText);
      } catch {
        // Not JSON (e.g. a proxy error page): reported by status below.
      }
      if (xhr.status >= 200 && xhr.status < 300) {
        resolve(body as FileDetails);
      } else {
        reject(new ApiError(xhr.status, body.detail ?? body.title ?? `Upload failed (${xhr.status})`, body.errors ?? []));
      }
    };
    xhr.onerror = () => reject(new ApiError(0, 'The upload was interrupted. Check your connection and try again.'));
    xhr.send(form);
  });
}
