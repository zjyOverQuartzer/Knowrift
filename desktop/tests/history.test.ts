import { describe, expect, it } from 'vitest'
import { allHistoryPages, filterHistory, historyRows } from '../src/history'

const time = new Date(2026, 2, 5, 9, 3, 7).getTime()
const session = { sessionId: 's', mode: 'DAILY' as const, topic: '微链', headSavepointId: 'save',
  activeDraftId: null, status: 'SAVED_INCOMPLETE' as const, savedAtMs: time }
const model = { sessionId: 's', scopeRef: 'scope', title: '微链', version: 1, done: 1, total: 3, correct: 1,
  fixed: 0, current: true, retested: 0, retestCorrect: 0 }
const interview = { id: 'i', scene: 'Java 后端', scope: 'scope', started: time, count: 2, finished: true }

describe('project history', () => {
  it('combines matching session ids only, retains both actions and sorts unknown times last', () => {
    const rows = historyRows([session, { ...session, sessionId:'older', savedAtMs:null },
      { ...session, sessionId:'new', answeredAtMs:time+5 }], [model], [])
    expect(rows.map(r => r.session?.sessionId)).toEqual(['new','s','older'])
    expect(rows[1].practice).toBe(model)
    expect(rows[1].session).toBe(session)
  })
  it('filters within one category by name, date or time and preserves newest first', () => {
    const rows = historyRows([session], [], [interview, {...interview,id:'new',started:time+1}])
    for (const query of ['JAVA', '后端 2026/3/5', '2026-03-05 09:03', '3月5日', '09:03:07', '']) {
      expect(filterHistory(rows,'interview',query).map(r=>r.interview?.id)).toEqual(['new','i'])
    }
    expect(filterHistory(rows,'daily','Java')).toHaveLength(0)
    expect(filterHistory(rows,'daily','微链')).toHaveLength(1)
  })
  it('includes older pages in searches', async () => {
    const items = await allHistoryPages(async offset => ({ items: [offset], more: offset < 2 }))
    expect(items).toEqual([0,1,2])
  })
})
