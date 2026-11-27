import { useContext } from 'react'
import { ConfirmContext, type ConfirmFn } from '../confirmContext'

/** In-app replacement for window.confirm(): `if (!(await confirm({ title, message }))) return`. */
export function useConfirm(): ConfirmFn {
  const confirm = useContext(ConfirmContext)
  if (!confirm) throw new Error('useConfirm must be used inside <ConfirmProvider>')
  return confirm
}
