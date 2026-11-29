import { expect, test } from '@playwright/test'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * Economic calendar workflow: import a calendar CSV -> browse the week -> backtest with the news
 * filter -> see the skipped entries. Prices and events are SYNTHETIC test data, not market data.
 */
test('calendar import and news-filtered backtest', async ({ page }) => {
  const prices = readFileSync(join(import.meta.dirname, '..', '..', 'samples', 'SYNTHETIC_EURUSD_M1_2024-01-08_3d.csv'))
  await page.goto('/#/data')
  await page.getByLabel('CSV file').setInputFiles({ name: 'SYNTHETIC_EURUSD_M1_2024-01-08_3d.csv', mimeType: 'text/csv', buffer: prices })
  await page.getByRole('button', { name: 'Import' }).click()
  await expect(page.getByText('completed').first()).toBeVisible({ timeout: 20_000 })

  // One synthetic high-impact USD release every hour: with 30 minutes either side, no time is clear.
  const lines = ['datetime,currency,impact,event,forecast']
  for (let h = 0; h <= 3 * 24; h++) lines.push(`${new Date(Date.UTC(2024, 0, 8, h)).toISOString()},USD,High,SYNTHETIC hourly release,1.0`)
  await page.getByRole('navigation').getByRole('button', { name: 'Calendar' }).click()
  await page.getByLabel('Calendar CSV file').setInputFiles({ name: 'synthetic-calendar.csv', mimeType: 'text/csv', buffer: Buffer.from(lines.join('\n')) })
  await page.getByLabel('Calendar covers from').fill('2024-01-07')
  await page.getByLabel('Calendar covers to').fill('2024-01-11')
  await page.getByRole('button', { name: 'Import calendar' }).click()
  await expect(page.getByText('Imported 73 event(s)')).toBeVisible()

  await page.getByLabel('Go to date').fill('2024-01-09')
  await expect(page.getByText('SYNTHETIC hourly release').first()).toBeVisible()
  await expect(page.getByText(/^Tuesday/)).toBeVisible()
  await expect(page.getByText('Trading sessions', { exact: false })).toBeVisible()

  // Backtest with the news filter on.
  await page.getByRole('navigation').getByRole('button', { name: 'Backtesting' }).click()
  await page.getByLabel('Strategy', { exact: true }).selectOption({ label: 'EMA crossover' })
  const params = page.locator('details', { hasText: /^Parameters/ })
  await params.locator('summary').click()
  await params.locator('label', { hasText: 'Timeframe' }).getByRole('combobox').selectOption({ label: 'M5' })
  await params.locator('label', { hasText: 'Fast EMA' }).getByRole('spinbutton').fill('10')
  await params.locator('label', { hasText: 'Slow EMA' }).getByRole('spinbutton').fill('30')
  await page.getByLabel('Backtest from').fill('2024-01-08')
  await page.getByLabel('Backtest to').fill('2024-01-10')
  await page.locator('summary', { hasText: 'News filter' }).click()
  await page.getByLabel('Backtest news filter').check()
  await page.getByLabel('Run name (optional)').fill('News filtered EMA')
  await page.getByRole('button', { name: 'Run backtest' }).click()
  await expect(page.getByRole('heading', { name: 'News filtered EMA' })).toBeVisible()
  await expect(page.getByText('Performance')).toBeVisible({ timeout: 30_000 })

  const panel = page.locator('section', { has: page.getByRole('heading', { name: 'News filter', exact: true }) })
  await expect(panel).toBeVisible()
  await expect(panel.getByText('Calendar coverage of window')).toBeVisible()
  const skipped = panel.locator('div', { has: page.getByText('Skipped (news blackout)', { exact: true }) }).last()
  await expect(skipped.locator('.num')).not.toHaveText('0')
  await expect(panel.getByText(/High-impact USD SYNTHETIC hourly release/).first()).toBeVisible()
  await expect(page.getByRole('button', { name: 'Trades (0)' })).toBeVisible()
})
