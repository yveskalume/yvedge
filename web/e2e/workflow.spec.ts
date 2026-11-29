import { expect, test } from '@playwright/test'

/**
 * Critical workflow: import data -> open replay -> place a trade -> stop/target executes ->
 * P&L is shown -> trade appears in the journal. Uses a small SYNTHETIC dataset (a steady rise),
 * never presented as real market data.
 */
function syntheticCsv(): string {
  const start = Date.parse('2024-02-05T00:00:00Z') // a week the backtest test does not use
  const rows = ['time,open,high,low,close,volume']
  for (let i = 0; i < 3 * 1440; i++) {
    const o = 1.1 + i * 0.00001
    const c = o + 0.00001
    rows.push(`${new Date(start + i * 60000).toISOString()},${o.toFixed(5)},${(c + 0.00002).toFixed(5)},${(o - 0.00002).toFixed(5)},${c.toFixed(5)},1`)
  }
  return rows.join('\n')
}

test('import, replay, trade and journal', async ({ page, request }) => {
  // Import through the UI.
  await page.goto('/#/data')
  await page.getByLabel('CSV file').setInputFiles({ name: 'synthetic.csv', mimeType: 'text/csv', buffer: Buffer.from(syntheticCsv()) })
  await page.getByRole('button', { name: 'Import' }).click()
  const importRow = page.getByRole('row', { name: /CSV import of synthetic\.csv/ })
  await expect(importRow.getByText('completed')).toBeVisible({ timeout: 20_000 })
  await expect(importRow.getByText('4,320')).toBeVisible()

  // Create a replay session starting on day 2.
  await page.getByRole('navigation').getByRole('button', { name: 'Market Replay' }).click()
  await page.getByLabel('Replay start').fill('2024-02-06T00:00')
  await page.getByRole('button', { name: 'Create and open' }).click()
  await expect(page.getByTestId('sim-time')).toHaveText('2024-02-06 00:00')

  // Reveal one minute, then buy 0.10 lots with a stop and a target.
  await page.getByRole('button', { name: 'Next minute' }).click()
  await expect(page.getByTestId('sim-time')).toHaveText('2024-02-06 00:01')
  await page.getByLabel('Lots').fill('0.10')
  await page.getByLabel('Stop loss').fill('1.11200')
  await page.getByLabel('Take profit').fill('1.11700')
  await page.getByRole('button', { name: /^Buy/ }).click()
  await expect(page.getByText('Pending orders (1)')).toBeVisible()

  // Advance candle by candle on M15 until the target is hit.
  await page.getByRole('button', { name: 'M15' }).first().click()
  for (let i = 0; i < 20; i++) {
    await page.getByRole('button', { name: 'Next candle' }).click()
    if (await page.getByText('History (1)').isVisible()) break
  }
  await page.getByText('History (1)').click()
  const row = page.locator('table.data-table tbody tr').first()
  await expect(row).toContainText('take profit')
  await expect(row).toContainText('24.20')

  // The trade is in the journal and can be annotated.
  await page.getByRole('navigation').getByRole('button', { name: 'Trading Journal' }).click()
  await page.getByLabel('Filter source').selectOption('replay')
  await page.locator('table.data-table tbody tr').first().click()
  await page.getByRole('button', { name: 'Followed' }).click()
  await page.getByRole('textbox', { name: 'Notes', exact: true }).fill('Synthetic test trade')
  await page.getByRole('button', { name: 'Save journal entry' }).click()
  await expect(page.getByText('Journal entry saved')).toBeVisible()

  const trades = await (await request.get('/api/trades?source=replay')).json()
  expect(trades).toHaveLength(1)
  expect(trades[0].trade.netPnl).toBe('24.20')
  expect(trades[0].journal.notes).toBe('Synthetic test trade')
})
