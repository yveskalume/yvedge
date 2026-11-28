import { describe, expect, it } from 'vitest'
import { makeTimeMapper, segmentDistance } from './drawings'

describe('time mapper', () => {
  const min = 60000
  // Bars with a weekend-like gap between index 2 and 3.
  const times = [0, min, 2 * min, 100 * min, 101 * min]
  const m = makeTimeMapper(times, min)
  it('maps exact bar times to indexes', () => {
    expect(m.toLogical(0)).toBe(0)
    expect(m.toLogical(100 * min)).toBe(3)
  })
  it('interpolates inside a bar and does not stretch across gaps', () => {
    expect(m.toLogical(1.5 * min)).toBeCloseTo(1.5)
    expect(m.toLogical(50 * min)).toBe(3) // inside the gap: clamps to the next bar
  })
  it('extrapolates beyond the data', () => {
    expect(m.toLogical(103 * min)).toBe(6)
    expect(m.toLogical(-2 * min)).toBe(-2)
  })
})

describe('segmentDistance', () => {
  it('measures to the closest point of the segment', () => {
    expect(segmentDistance(5, 5, 0, 0, 10, 0)).toBe(5)
    expect(segmentDistance(15, 0, 0, 0, 10, 0)).toBe(5)
  })
})
