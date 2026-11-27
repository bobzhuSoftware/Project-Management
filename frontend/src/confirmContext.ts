import { createContext } from 'react'

export interface ConfirmOptions {
  title: string
  message: string
  /** Label of the confirming button; defaults to "OK". */
  confirmLabel?: string
  /** Styles the confirming button as destructive. */
  danger?: boolean
}

/** Shows a confirmation dialog; resolves true when the user confirms, false when cancelled. */
export type ConfirmFn = (options: ConfirmOptions) => Promise<boolean>

export const ConfirmContext = createContext<ConfirmFn | null>(null)
