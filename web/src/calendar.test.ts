import { describe, expect, it } from 'vitest'
import { coversRange, dayBounds, groupByDay, relativeTime, weekBounds } from './calendar'

const at = (s: string) => Date.parse(s)

describe('weekBounds', () => {
  it('starts weeks on Monday in the display time zone', () => {
    // Wednesday 2024-01-10.
    expect(weekBounds(at('2024-01-10T12:00:00Z'), 'UTC')).toEqual([at('2024-01-08T00:00:00Z'), at('2024-01-15T00:00:00Z')])
    // Sunday 23:30 UTC is already Monday in Tokyo.
    expect(weekBounds(at('2024-01-14T23:30:00Z'), 'Asia/Tokyo')).toEqual([at('2024-01-14T15:00:00Z'), at('2024-01-21T15:00:00Z')])
    // The week of the US DST change (Sunday 2024-03-10) is 167 hours long in New York.
    const [a, b] = weekBounds(at('2024-03-06T12:00:00Z'), 'America/New_York')
    expect(a).toBe(at('2024-03-04T05:00:00Z'))
    expect(b).toBe(at('2024-03-11T04:00:00Z'))
  })
  it('gives local day bounds', () => {
    expect(dayBounds(at('2024-07-10T02:00:00Z'), 'America/New_York')).toEqual([at('2024-07-09T04:00:00Z'), at('2024-07-10T04:00:00Z')])
  })
})

describe('relativeTime', () => {
  it('formats past and future offsets', () => {
    const now = at('2024-01-10T12:00:00Z')
    expect(relativeTime(now + 5 * 60000, now)).toBe('in 5m')
    expect(relativeTime(now + 125 * 60000, now)).toBe('in 2h 05m')
    expect(relativeTime(now - 15 * 60000, now)).toBe('15m ago')
    expect(relativeTime(now + 3 * 86400000 + 4 * 3600000, now)).toBe('in 3d 4h')
  })
})

describe('groupByDay', () => {
  it('groups consecutive items by local day', () => {
    const items = [at('2024-01-10T22:00:00Z'), at('2024-01-11T01:00:00Z'), at('2024-01-11T09:00:00Z')]
    expect(groupByDay(items, x => x, 'UTC').map(g => [g.day, g.items.length])).toEqual([['2024-01-10', 1], ['2024-01-11', 2]])
    expect(groupByDay(items, x => x, 'America/New_York').map(g => [g.day, g.items.length])).toEqual([['2024-01-10', 2], ['2024-01-11', 1]])
  })
})

describe('coversRange', () => {
  it('joins adjacent and overlapping periods', () => {
    expect(coversRange([{ from: 0, to: 10 }, { from: 10, to: 20 }], 2, 18)).toBe(true)
    expect(coversRange([{ from: 5, to: 12 }, { from: 0, to: 6 }], 0, 12)).toBe(true)
    expect(coversRange([{ from: 0, to: 9 }, { from: 10, to: 20 }], 2, 18)).toBe(false)
    expect(coversRange([], 0, 1)).toBe(false)
  })
})
