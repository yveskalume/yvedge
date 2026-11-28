import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import './index.css'
import { App } from './App'

try {
  const s = JSON.parse(localStorage.getItem('yvedge.settings') ?? '{}')
  document.documentElement.dataset.theme = s.theme ?? 'dark'
} catch {
  document.documentElement.dataset.theme = 'dark'
}

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <App />
  </StrictMode>,
)
