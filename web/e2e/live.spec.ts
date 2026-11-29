import { expect, test } from '@playwright/test'

/**
 * Live assistant workflow on the SIMULATED feed (replay of stored history, labelled as such):
 * scanner -> setup with explanation -> record the trade placed manually -> close it -> journal.
 * Uses a small SYNTHETIC random walk in a week no other spec uses; never presented as market data.
 */
function syntheticCsv(): string {
  const start = Date.parse('2024-03-04T00:00:00Z') // Monday
  let seed = 7
  const rnd = () => { seed = (seed * 1103515245 + 12345) % 2147483648; return seed / 2147483648 }
  const rows = ['time,open,high,low,close,volume']
  let p = 1.1
  for (let i = 0; i < 2 * 1440; i++) {
    const o = p, c = o + (rnd() - 0.5) * 0.0006
    const h = Math.max(o, c) + rnd() * 0.0002, l = Math.min(o, c) - rnd() * 0.0002
    p = c
    rows.push(`${new Date(start + i * 60000).toISOString()},${o.toFixed(5)},${h.toFixed(5)},${l.toFixed(5)},${c.toFixed(5)},1`)
  }
  return rows.join('\n')
}

test('simulated live feed, setups and manual trade recording', async ({ page, request }) => {
  await page.goto('/#/data')
  await page.getByLabel('CSV file').setInputFiles({ name: 'live-synthetic.csv', mimeType: 'text/csv', buffer: Buffer.from(syntheticCsv()) })
  await page.getByRole('button', { name: 'Import' }).click()
  await expect(page.getByRole('row', { name: /CSV import of live-synthetic\.csv/ }).first().getByText('completed')).toBeVisible({ timeout: 20_000 })

  const scanner = await request.put('/api/live/scanner', { data: {
    enabled: true, expiryMinutes: 5, lookbackDays: 2, maxSpreadMultiple: 10, maxEntryDeviationR: 5,
    entries: [{ id: 'e2e', name: 'EMA 3/8 M1 (e2e)', strategyId: 'ema-crossover', params: { timeframe: 0, fast: 3, slow: 8, slAtr: 2 }, symbols: ['EURUSD'] }],
  } })
  expect(scanner.ok(), await scanner.text()).toBeTruthy()

  await page.getByRole('navigation').getByRole('button', { name: 'Live' }).click()
  await expect(page.getByTestId('live-state')).toHaveText('Disconnected')
  await page.getByLabel('Simulation start').fill('2024-03-05T10:00')
  await page.getByLabel('Simulation speed').selectOption('60')
  await page.getByRole('button', { name: 'Simulate' }).click()
  await expect(page.getByTestId('live-state')).toHaveText('Connected')
  await expect(page.getByText('SIMULATED', { exact: true })).toBeVisible()

  // A setup appears in the table and as an in-app notification.
  const firstSetup = page.locator('table.data-table tbody tr', { hasText: 'EMA 3/8 M1 (e2e)' }).first()
  await expect(firstSetup).toBeVisible({ timeout: 45_000 })
  await firstSetup.click()
  await expect(page.getByText('Produced from the SIMULATED feed')).toBeVisible()
  await expect(page.getByText('Invalidated if')).toBeVisible()
  await page.getByRole('button', { name: 'Disconnect' }).click()
  await expect(page.getByTestId('live-state')).toHaveText('Disconnected')

  // Record the trade as if it had been placed at the broker, at a slightly worse price.
  await page.getByRole('button', { name: 'I placed this trade' }).click()
  await page.getByLabel('Actual entry price').fill('1.10000')
  await page.getByRole('button', { name: 'Save', exact: true }).click()
  await expect(page.getByText('Live trade recorded')).toBeVisible()

  await page.getByRole('button', { name: 'My live trades' }).click()
  await page.getByRole('button', { name: 'Record close' }).click()
  await page.getByLabel('Actual exit price').fill('1.10000')
  await page.getByRole('button', { name: 'Save and add to journal' }).click()
  await expect(page.getByText('Trade closed and added to the journal')).toBeVisible()

  await page.getByRole('navigation').getByRole('button', { name: 'Trading Journal' }).click()
  await page.getByLabel('Filter source').selectOption('live')
  await expect(page.locator('table.data-table tbody tr').first()).toContainText('EURUSD')
})
