import { useCallback, useState } from 'react'

/** Ids (projects or launches) with an operation in flight; any number can be busy at the same time. */
export function useBusy() {
  const [busy, setBusy] = useState<ReadonlySet<string>>(() => new Set())

  const runBusy = useCallback(async <T,>(id: string, task: () => Promise<T>): Promise<T> => {
    setBusy(s => new Set(s).add(id))
    try {
      return await task()
    } finally {
      setBusy(s => {
        const next = new Set(s)
        next.delete(id)
        return next
      })
    }
  }, [])

  return { busy, runBusy }
}
