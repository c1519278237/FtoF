// Only cumulative summaries are queued. Intermediate samples may be superseded,
// but an earlier request must never complete after the final request.
export function createSummaryQueue<T>(save: (summary: T) => Promise<unknown>) {
  let pending: T | undefined;
  let running: Promise<boolean> | undefined;
  let frozen = false;
  let lastAttempt = -Infinity;
  let persisted = false;
  let finalValue: T | undefined;

  const drain = async () => {
    while (pending !== undefined) {
      const next = pending;
      pending = undefined;
      try {
        await save(next);
        persisted = true;
      } catch {
        persisted = false;
      }
    }
    running = undefined;
    return persisted;
  };

  function enqueue(summary: T) {
    pending = summary;
    if (!running) running = Promise.resolve().then(drain);
    return running;
  }

  return {
    observe(summary: T, now: number) {
      if (frozen) return;
      finalValue = summary;
      if (now - lastAttempt < 7000) return;
      lastAttempt = now;
      return enqueue(summary);
    },
    finish(snapshot?: T): Promise<boolean> {
      if (!frozen) {
        frozen = true;
        if (snapshot !== undefined) finalValue = snapshot;
        if (finalValue === undefined) return Promise.resolve(true);
        return enqueue(finalValue);
      }
      if (running) return running;
      if (persisted || finalValue === undefined) return Promise.resolve(true);
      return enqueue(finalValue);
    },
  };
}
