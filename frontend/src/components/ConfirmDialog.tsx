import { useCallback, useEffect, useRef, useState, type ReactNode } from 'react'
import { ConfirmContext, type ConfirmOptions } from '../confirmContext'

interface Pending extends ConfirmOptions {
  resolve: (ok: boolean) => void
}

/** Provides {@link useConfirm} and renders its dialog above everything else. */
export function ConfirmProvider({ children }: { children: ReactNode }) {
  const [pending, setPending] = useState<Pending | null>(null)

  const confirm = useCallback((options: ConfirmOptions) =>
    new Promise<boolean>(resolve => setPending({ ...options, resolve })), [])

  const settle = useCallback((ok: boolean) => {
    pending?.resolve(ok)
    setPending(null)
  }, [pending])

  return (
    <ConfirmContext.Provider value={confirm}>
      {children}
      {pending && <ConfirmDialog {...pending} onSettle={settle} />}
    </ConfirmContext.Provider>
  )
}

function ConfirmDialog({ title, message, confirmLabel = 'OK', danger = false, onSettle }:
  ConfirmOptions & { onSettle: (ok: boolean) => void }) {
  const cancelRef = useRef<HTMLButtonElement>(null)

  useEffect(() => {
    // Focus Cancel, so Enter never confirms a destructive action by accident.
    cancelRef.current?.focus()
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') { e.stopPropagation(); onSettle(false) }
    }
    window.addEventListener('keydown', onKey, true)
    return () => window.removeEventListener('keydown', onKey, true)
  }, [onSettle])

  return (
    <div className="modal-backdrop confirm-backdrop" onClick={() => onSettle(false)}>
      <div className="modal message-dialog confirm" onClick={e => e.stopPropagation()}>
        <h2>
          <span className="message-dialog-icon">?</span>
          {title}
        </h2>
        <div className="modal-body">
          <p className="message-dialog-text">{message}</p>
        </div>
        <div className="form-actions">
          <button ref={cancelRef} onClick={() => onSettle(false)}>Cancel</button>
          <button className={danger ? 'danger' : 'primary'} onClick={() => onSettle(true)}>{confirmLabel}</button>
        </div>
      </div>
    </div>
  )
}
