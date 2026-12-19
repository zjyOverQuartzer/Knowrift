import type { InsightFinding, InsightPoint } from './bridge/insights'

export const graphStates = {
  mastered: '已掌握',
  review: '待复测',
  unchecked: '未检验',
} as const
export type GraphFilter = 'all' | keyof typeof graphStates

export function matchingGraphPoints(points: InsightPoint[], query: string, topicMatch: boolean, filter: GraphFilter,
                                    state: (point: InsightPoint) => keyof typeof graphStates) {
  return points.filter(point => (topicMatch || point.title.toLowerCase().includes(query))
    && (filter === 'all' || state(point) === filter))
}

export function pointState(point: InsightPoint, findings: InsightFinding[]): keyof typeof graphStates {
  const needsReview = findings.some(finding => finding.source.id === point.id && finding.status !== 'FIXED')
  return needsReview ? 'review' : point.evaluated ? 'mastered' : 'unchecked'
}

export function visiblePrerequisites<T extends {src: string; dst: string; status: string}>(
  edges: T[], visibleIds: ReadonlySet<string>,
) {
  return edges.filter(edge => ['VALID', 'PENDING'].includes(edge.status)
    && visibleIds.has(edge.src) && visibleIds.has(edge.dst))
}
