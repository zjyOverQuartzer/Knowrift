import { allHistoryPages, historyRows } from './history'
import { practice, type PracticeHistory, type InterviewHistory } from './bridge/practice'
import { listSessionHistory, type HistoryPage } from './bridge/session-lifecycle'

async function loadSessions(projectId: string) {
  const sessions: HistoryPage['items'] = []
  let cursor: string | undefined
  do {
    const page = await listSessionHistory({ projectId, cursor, requestId: crypto.randomUUID() })
    sessions.push(...page.items)
    cursor = page.nextCursor ?? undefined
  } while (cursor)
  return sessions
}

export async function projectHistory(id: string) {
  const [local, online, rounds] = await Promise.allSettled([
    loadSessions(id),
    allHistoryPages(offset => practice<PracticeHistory>(id, '', 'history', offset)),
    allHistoryPages(offset => practice<InterviewHistory>(id, '', 'interview-list', offset)),
  ])
  const rows = historyRows(local.status === 'fulfilled' ? local.value : [],
    online.status === 'fulfilled' ? online.value : [], rounds.status === 'fulfilled' ? rounds.value : [])
  return { rows, dailyFailed: local.status === 'rejected' || online.status === 'rejected',
    interviewFailed: rounds.status === 'rejected' }
}
