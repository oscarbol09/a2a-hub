export function getApiErrorMessage(error: unknown, fallback: string): string {
  const err = error as {
    message?: unknown;
    response?: { data?: { detail?: unknown; message?: unknown; title?: unknown } };
  } | null;
  const data = err?.response?.data;

  if (typeof data?.detail === 'string' && data.detail.trim()) {
    return data.detail;
  }
  if (typeof data?.message === 'string' && data.message.trim()) {
    return data.message;
  }
  if (typeof data?.title === 'string' && data.title.trim()) {
    return data.title;
  }
  if (typeof err?.message === 'string' && err.message.trim()) {
    return err.message;
  }
  return fallback;
}
