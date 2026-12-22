import type { InterviewEntry, PracticeHistory } from './bridge/practice'
import type { SessionHistoryItem } from './bridge/session-lifecycle'

export type HistoryKind = 'daily' | 'interview'
type PracticeEntry = PracticeHistory['items'][number]
export interface HistoryRow {
  key: string
  kind: HistoryKind
  name: string
  time: number
  date: string
  session?: SessionHistoryItem
  practice?: PracticeEntry
  interview?: InterviewEntry
}

const pad = (value: number) => String(value).padStart(2, '0')
function localDate(time: number) {
  if (!time) return '时间未记录'
  const d = new Date(time)
  return `${d.getFullYear()}-${pad(d.getMonth()+1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`
}

export function historyRows(sessions: SessionHistoryItem[], practices: PracticeEntry[], interviews: InterviewEntry[]) {
  const rows: HistoryRow[] = []
  const byId = new Map(sessions.map(s => [s.sessionId, s]))
  function addCheck(session?: SessionHistoryItem, practice?: PracticeEntry) {
    const time = Math.max(session?.savedAtMs ?? 0, session?.answeredAtMs ?? 0, practice?.startedAtMs ?? 0)
    rows.push({
      key: session ? 'session:' + session.sessionId : 'practice:' + practice?.scopeRef,
      kind: session?.mode === 'INTERVIEW' ? 'interview' : 'daily',
      name: practice?.title || session?.topic || '未命名检验',
      time, date: localDate(time), session, practice,
    })
  }
  for (const practice of practices) {
    const session = practice.sessionId ? byId.get(practice.sessionId) : undefined
    if (session) byId.delete(session.sessionId)
    addCheck(session, practice)
  }
  for (const session of byId.values()) addCheck(session)
  for (const interview of interviews) {
    rows.push({ key: 'interview:' + interview.id, kind: 'interview', name: interview.scene,
      time: interview.started, date: localDate(interview.started), interview })
  }
  return rows.sort((a,b) => b.time - a.time)
}

function dateKeyword(value: string) {
  return value.replace(/[年/月.]/g, '-').replace(/日/g, '').replace(/：/g, ':')
    .replace(/(^|[-:])([0-9])(?=[-:]|$)/g, (_, separator, digit) => separator + '0' + digit)
}

export function filterHistory(rows: HistoryRow[], kind: HistoryKind, query: string) {
  const words = query.trim().toLowerCase().split(/\s+/)
  return rows.filter(row => {
    if (row.kind !== kind) return false
    const name = [row.name, row.session?.topic, row.practice && 'DeepSeek'].join(' ').toLowerCase()
    return words.every(word => name.includes(word) || row.date.includes(dateKeyword(word)))
  })
}

export async function allHistoryPages<T>(fetchPage: (offset: number) => Promise<{ items: T[]; more: boolean }>) {
  const items: T[] = []
  for (;;) {
    const page = await fetchPage(items.length)
    items.push(...page.items)
    if (!page.more) return items
    if (!page.items.length) throw new Error('History page did not advance')
  }
}
