import { expect, test } from '@playwright/test'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * Critical workflow: import data -> configure strategy -> run backtest -> inspect a trade ->
 * review performance. Uses the bundled SYNTHETIC sample dataset (not market data).
 */
test('backtest workflow', async ({ page }) => {
  const csv = readFileSync(join(import.meta.dirname, '..', '..', 'samples', 'SYNTHETIC_EURUSD_M1_2024-01-08_3d.csv'))
  await page.goto('/#/data')
  await page.getByLabel('CSV file').setInputFiles({ name: 'SYNTHETIC_EURUSD_M1_2024-01-08_3d.csv', mimeType: 'text/csv', buffer: csv })
  await page.getByRole('button', { name: 'Import' }).click()
  await expect(page.getByText('completed')).toBeVisible({ timeout: 20_000 })

  // Save a configuration on the Strategies page.
  await page.getByRole('navigation').getByRole('button', { name: 'Strategies' }).click()
  await page.locator('div', { hasText: /^EMA crossoverv1/ }).getByRole('button', { name: 'Configure' }).click()
  const name = page.locator('label', { hasText: 'Name' }).getByRole('textbox')
  await name.fill('EMA 10/30 M5 test')
  await page.locator('label', { hasText: 'Timeframe' }).getByRole('combobox').selectOption({ label: 'M5' })
  await page.locator('label', { hasText: 'Fast EMA' }).getByRole('spinbutton').fill('10')
  await page.locator('label', { hasText: 'Slow EMA' }).getByRole('spinbutton').fill('30')
  await page.getByRole('button', { name: 'Save', exact: true }).click()
  await expect(page.getByText('Configuration saved')).toBeVisible()

  // Run it with an in/out-of-sample split.
  await page.getByRole('navigation').getByRole('button', { name: 'Backtesting' }).click()
  await page.getByLabel('Strategy', { exact: true }).selectOption({ label: 'EMA 10/30 M5 test' })
  await page.getByLabel('Backtest from').fill('2024-01-08')
  await page.getByLabel('Backtest to').fill('2024-01-10')
  await page.getByRole('button', { name: 'Run backtest' }).click()
  await expect(page.getByRole('heading', { name: /EMA 10\/30 M5 test/ })).toBeVisible()
  await expect(page.getByText('Performance')).toBeVisible({ timeout: 30_000 })
  await expect(page.getByText('Profit factor')).toBeVisible()
  await expect(page.getByText(/too few to draw statistical conclusions/)).toBeVisible()

  // Inspect a trade.
  await page.getByRole('button', { name: /^Trades \(/ }).click()
  await page.getByRole('button', { name: 'Inspect' }).first().click()
  await expect(page.getByText('Entry conditions')).toBeVisible()
  await expect(page.getByText(/crossed (above|below) EMA 30/).first()).toBeVisible()
  await page.keyboard.press('Escape')

  // Validation segments exist.
  await page.getByRole('button', { name: /^Validation \(2\)/ }).click()
  await expect(page.getByText('In-sample (70%)')).toBeVisible()
  await expect(page.getByText('Out-of-sample (30%)')).toBeVisible()
})
