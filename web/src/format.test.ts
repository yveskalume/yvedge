import { describe, expect, it } from 'vitest'
import { formatMoney, formatPrice, parseDecimal, timeZoneOffsetMinutes, toChartTime, zonedLocalToMs, formatDateTime, durationLabel } from './format'

describe('formatMoney', () => {
  it('groups thousands without floating point', () => {
    expect(formatMoney('10363.00')).toBe('10,363.00')
    expect(formatMoney('-1234567.5')).toBe('-1,234,567.50')
    expect(formatMoney('0.1')).toBe('0.10')
    expect(formatMoney('-0.00')).toBe('0.00')
    expect(formatMoney(null)).toBe('-')
  })
})

describe('formatPrice', () => {
  it('respects instrument precision', () => {
    expect(formatPrice('1.1', 5)).toBe('1.10000')
    expect(formatPrice(2034.5, 3)).toBe('2034.500')
  })
})

describe('parseDecimal', () => {
  it('accepts plain decimals only', () => {
    expect(parseDecimal(' 1,25 ')).toBe('1.25')
    expect(parseDecimal('1e5')).toBeNull()
    expect(parseDecimal('')).toBeNull()
  })
})

describe('time zones', () => {
  const winter = Date.parse('2024-01-10T12:00:00Z')
  const summer = Date.parse('2024-07-10T12:00:00Z')
  it('computes DST-aware offsets', () => {
    expect(timeZoneOffsetMinutes(winter, 'Europe/London')).toBe(0)
    expect(timeZoneOffsetMinutes(summer, 'Europe/London')).toBe(60)
    expect(timeZoneOffsetMinutes(summer, 'America/New_York')).toBe(-240)
    expect(timeZoneOffsetMinutes(winter, 'UTC')).toBe(0)
  })
  it('shifts chart times by the local offset', () => {
    expect(toChartTime(summer, 'Europe/London')).toBe(summer / 1000 + 3600)
    expect(toChartTime(summer, 'UTC')).toBe(summer / 1000)
  })
  it('round-trips wall-clock input', () => {
    expect(zonedLocalToMs('2024-07-10T13:00', 'Europe/London')).toBe(summer)
    expect(zonedLocalToMs('2024-01-10T12:00', 'UTC')).toBe(winter)
    expect(formatDateTime(summer, 'America/New_York')).toBe('2024-07-10 08:00')
  })
})

describe('durationLabel', () => {
  it('is compact', () => {
    expect(durationLabel(45 * 60000)).toBe('45m')
    expect(durationLabel(125 * 60000)).toBe('2h 5m')
    expect(durationLabel(50 * 3600000)).toBe('2d 2h')
  })
})
