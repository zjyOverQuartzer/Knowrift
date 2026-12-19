import { expect, it } from 'vitest'
import { matchingGraphPoints, pointState, visiblePrerequisites } from './insight-graph'
import type { InsightFinding, InsightPoint } from './bridge/insights'

const point: InsightPoint = { id: 'p', title: '栈', revision: 'a', fragment: 'f', quote: '', evaluated: false }
const finding = (status: string): InsightFinding => ({
  id: status, source: point, title: point.title, prompt: '', detail: '', status, answer: '',
  session: null, savepoint: null, index: null,
})

it('uses unresolved findings before mastery and keeps untested points distinct', () => {
  expect(pointState(point, [])).toBe('unchecked')
  expect(pointState({ ...point, evaluated: true }, [])).toBe('mastered')
  expect(pointState({ ...point, evaluated: true }, [finding('FIXED')])).toBe('mastered')
  expect(pointState({ ...point, evaluated: true }, [finding('FIXED'), finding('INCOMPLETE')])).toBe('review')
})

it('only displays recorded active or pending edges between visible topics', () => {
  const edges = [
    { src: 'a', dst: 'b', status: 'VALID' },
    { src: 'b', dst: 'c', status: 'PENDING' },
    { src: 'b', dst: 'a', status: 'REVOKED' },
    { src: 'c', dst: 'hidden', status: 'VALID' },
  ]
  expect(visiblePrerequisites(edges, new Set(['a', 'b', 'c']))).toEqual(edges.slice(0, 2))
  expect(visiblePrerequisites([], new Set(['a', 'b']))).toEqual([])
})

it('combines title or matching topic with the active status filter', () => {
  const review = { ...point, id: 'r', title: '队列', evaluated: true }
  const items = [point, review]
  const state = (item: InsightPoint) => pointState(item, [{ ...finding('INCORRECT'), source: review }])
  expect(matchingGraphPoints(items, '栈', false, 'review', state)).toEqual([])
  expect(matchingGraphPoints(items, '队列', false, 'review', state)).toEqual([review])
  expect(matchingGraphPoints(items, '资料主题', true, 'unchecked', state)).toEqual([point])
})
