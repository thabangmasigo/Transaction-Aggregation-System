// What the APIs return (the worker's file API through the gateway, and the gateway's /api/me).

export type FileState = 'QUEUED' | 'PROCESSING' | 'COMPLETED' | 'REJECTED' | 'FAILED' | 'CANCELLED';

export const FINAL_STATES: readonly FileState[] = ['COMPLETED', 'REJECTED', 'FAILED', 'CANCELLED'];

export function isFinal(state: FileState): boolean {
  return FINAL_STATES.includes(state);
}

export interface Me {
  username: string;
  name: string | null;
  roles: string[];
}

export interface FileSummary {
  fileId: string;
  fileName: string | null;
  state: FileState;
  receivedAt: string;
  finishedAt: string | null;
  recordsSent: number;
  expectedRecordCount: number | null;
  badRecords: number | null;
  progress: number | null;
  submittedBy: string | null;
  sizeBytes: number | null;
}

export interface FilePage {
  files: FileSummary[];
  page: number;
  size: number;
  totalElements: number;
  totalPages: number;
}

export interface FileDetails {
  fileId: string;
  fileName: string | null;
  state: FileState;
  sourceSystem: string | null;
  businessDate: string | null;
  format: string | null;
  sizeBytes: number | null;
  submittedBy: string | null;
  receivedAt: string;
  startedAt: string | null;
  checkpointedAt: string | null;
  finishedAt: string | null;
  recordsSent: number;
  recordsCreated: number;
  recordsDuplicate: number;
  recordsRead: number | null;
  expectedRecordCount: number | null;
  badRecords: number | null;
  badFileAvailable: boolean;
  progress: number | null;
  errors: string[];
  attempts: number;
  nextAttemptAt: string | null;
  lastError: string | null;
  cancelRequested: boolean;
}
