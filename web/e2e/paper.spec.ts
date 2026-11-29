import { expect, test } from '@playwright/test'

/**
 * Live paper trading on the SIMULATED feed (replay of stored history, labelled as such):
 * create a paper account -> market buy -> position -> close -> history -> journal.
 * Uses a small SYNTHETIC random walk in a week no other spec uses; never presented as market data.
 */
function syntheticCsv(): string {
  const start = Date.parse('2024-03-18T00:00:00Z') // Monday
  let seed = 11
  const rnd = () => { seed = (seed * 1103515245 + 12345) % 2147483648; return seed / 2147483648 }
  const rows = ['time,open,high,low,close,volume']
  let p = 1.09
  for (let i = 0; i < 2 * 1440; i++) {
    const o = p, c = o + (rnd() - 0.5) * 0.0006
    const h = Math.max(o, c) + rnd() * 0.0002, l = Math.min(o, c) - rnd() * 0.0002
    p = c
    rows.push(`${new Date(start + i * 60000).toISOString()},${o.toFixed(5)},${h.toFixed(5)},${l.toFixed(5)},${c.toFixed(5)},1`)
  }
  return rows.join('\n')
}

test('paper account on the simulated feed: order, position, close, journal', async ({ page, request }) => {
  // Another spec leaves the scanner on; its alerts are not part of this workflow.
  expect((await request.put('/api/live/scanner', { data: { enabled: false } })).ok()).toBeTruthy()
  await page.goto('/#/data')
  await page.getByLabel('CSV file').setInputFiles({ name: 'paper-synthetic.csv', mimeType: 'text/csv', buffer: Buffer.from(syntheticCsv()) })
  await page.getByRole('button', { name: 'Import' }).click()
  await expect(page.getByRole('row', { name: /CSV import of paper-synthetic\.csv/ }).first().getByText('completed')).toBeVisible({ timeout: 20_000 })

  // Without a feed, an account cannot be started.
  await page.getByRole('navigation').getByRole('button', { name: 'Paper Trading' }).click()
  await expect(page.getByText('No feed is connected')).toBeVisible()
  await expect(page.getByRole('button', { name: 'Start paper account' })).toBeDisabled()

  await page.getByRole('navigation').getByRole('button', { name: 'Live' }).click()
  await page.getByLabel('Simulation start').fill('2024-03-19T10:00')
  await page.getByLabel('Simulation speed').selectOption('60')
  await page.getByRole('button', { name: 'Simulate' }).click()
  await expect(page.getByTestId('live-state')).toHaveText('Connected')

  await page.getByRole('navigation').getByRole('button', { name: 'Paper Trading' }).click()
  await expect(page.getByText('The SIMULATED feed is connected')).toBeVisible()
  await page.getByLabel('Account name').fill('e2e paper')
  await page.getByLabel('Paper instrument').selectOption('EURUSD')
  await page.getByLabel('Paper strategy').selectOption('manual')
  await page.getByRole('button', { name: 'Start paper account' }).click()

  await expect(page.getByTestId('paper-status')).toHaveText('Running')
  await expect(page.getByText('SIMULATED FEED').first()).toBeVisible()
  await expect(page.getByText('SIMULATED feed: this account trades on a replay')).toBeVisible()

  await page.getByLabel('Paper lots').fill('0.10')
  await page.getByRole('button', { name: /^Buy/ }).click()
  await expect(page.getByText('BUY order queued')).toBeVisible()
  await expect(page.getByRole('button', { name: 'Positions (1)' })).toBeVisible({ timeout: 20_000 })

  await page.getByRole('button', { name: 'Positions (1)' }).click()
  // Dispatched directly: an in-app notification toast may sit over the right end of the table.
  await page.locator('table.data-table').getByRole('button', { name: 'Close', exact: true }).dispatchEvent('click')
  await expect(page.getByText('Close queued')).toBeVisible()
  await expect(page.getByRole('button', { name: 'History (1)' })).toBeVisible({ timeout: 20_000 })
  await page.getByRole('button', { name: 'History (1)' }).click()
  await expect(page.locator('table.data-table tbody tr').first()).toContainText('manual')

  await page.getByRole('button', { name: 'Performance' }).click()
  await expect(page.getByText('Results from the SIMULATED feed')).toBeVisible()

  await page.getByRole('navigation').getByRole('button', { name: 'Trading Journal' }).click()
  await page.getByLabel('Filter source').selectOption('paper')
  await expect(page.locator('table.data-table tbody tr').first()).toContainText('EURUSD')

  await page.getByRole('navigation').getByRole('button', { name: 'Live' }).click()
  await page.getByRole('button', { name: 'Disconnect' }).click()
  await expect(page.getByTestId('live-state')).toHaveText('Disconnected')
})
