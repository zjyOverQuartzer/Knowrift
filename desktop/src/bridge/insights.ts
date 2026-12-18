import { practice } from './practice'
export type InsightPoint = { id: string; title: string; revision: string; fragment: string; quote: string; evaluated: boolean }
export type InsightFinding = {
  id: string; title: string; prompt: string; status: string; detail: string; answer: string
  source: InsightPoint; session: string | null; savepoint: string | null; index: number | null
}
export type InsightSnapshot = { points: InsightPoint[]; findings: InsightFinding[]; code?: string }
export const readInsights = (project: string, scope: string) => practice<InsightSnapshot>(project, scope, 'insights', 0)
export const insightStatus = (status: string) => ({
  INCORRECT: '答错', INCOMPLETE: '漏答', FIXED: '已纠正',
}[status] ?? '待核对')
