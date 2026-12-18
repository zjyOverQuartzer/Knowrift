import { test, vi, expect } from 'vitest'
import DailyCheck from '../src/DailyCheck.vue'

vi.mock('vue', async importOriginal => ({
  ...await importOriginal<typeof import('vue')>(),
  useSSRContext: () => ({ modules: new Set<string>() }), onMounted: vi.fn(), onUnmounted: vi.fn(),
}))

test('IME confirmation leaves Enter with the candidate picker and keeps the final draft', () => {
  // Use the compiled Vue setup handlers directly. No operating-system IME is invoked.
  const setup = (DailyCheck as unknown as { setup: (props: object, context: object) => {
    onKey(event: Partial<KeyboardEvent>): void
    endComposition(event: { target: { value: string } }): void
    text: { value: string }
  } }).setup
  const page = setup({ ready: false, project: 'P', session: 'S' }, { expose: vi.fn(), emit: vi.fn() })
  const preventDefault = vi.fn()
  const shortcut = { key: 'Enter', ctrlKey: true, preventDefault }
  page.onKey({ ...shortcut, isComposing: true })
  page.onKey({ ...shortcut, keyCode: 229 })
  page.endComposition({ target: { value: '知隙' } })
  page.onKey(shortcut)
  expect(preventDefault).not.toHaveBeenCalled()
  expect(page.text.value).toBe('知隙')
})

vi.mock('../src/bridge/checks', async importOriginal => ({
  ...await importOriginal<typeof import('../src/bridge/checks')>(),
  answerReceipt: vi.fn(), submitAnswer: vi.fn(), pendingAnswer: vi.fn(),
  readCheck: vi.fn(), checkItems: vi.fn(), follow: vi.fn(), present: vi.fn(), clock: vi.fn(), pauseCheck: vi.fn(),
}))

test('S16: a shortcut and repeated button clicks share the lock until a definitive refusal', async () => {
  const bridge = await import('../src/bridge/checks')
  const send = vi.mocked(bridge.submitAnswer)
  const read = vi.mocked(bridge.answerReceipt)
  const setup = (DailyCheck as unknown as { setup: (props: object, context: object) => {
    onKey(event: Partial<KeyboardEvent>): void
    confirmAnswer(): Promise<void>
    reconcile(): Promise<void>
    lock: { value: string }
    text: { value: string }
    saved: { value: string }
    pair: { value: object }
    connected: { value: boolean }
  } }).setup
  const page = setup({ ready: true, project: 'P', session: 'S' }, { expose: vi.fn(), emit: vi.fn() })
  page.pair.value = { snapshot: { session: { presentation: { phase: 'ANSWERING' } } }, visible: { allowedActions: ['SUBMIT'] } }
  page.lock.value = 'NONE'
  page.connected.value = true
  page.saved.value = page.text.value = '原稿'
  type State = import('../src/bridge/checks').ReceiptState
  let finish!: (result: State) => void
  send.mockReturnValueOnce(new Promise<State>(resolve => { finish = resolve }))
  read.mockResolvedValueOnce({ status: 'PENDING' })
  const shortcut = { key: 'Enter', ctrlKey: true, preventDefault: vi.fn() }
  page.onKey(shortcut)
  await page.confirmAnswer()
  page.onKey(shortcut)
  expect(send).toHaveBeenCalledTimes(1)
  expect(page.lock.value).toBe('SUBMITTING')
  finish({ status: 'PENDING' })
  await vi.waitFor(() => expect(page.lock.value).toBe('PENDING'))
  await page.confirmAnswer()
  expect(send).toHaveBeenCalledTimes(1)
  read.mockResolvedValueOnce({ status: 'REJECTED' })
  await page.reconcile()
  expect(page.lock.value).toBe('NONE')
  expect(page.text.value).toBe('原稿')
})

test('WAITING keeps polling without presenting a stem or starting the clock', async () => {
  vi.stubGlobal('document', { hidden: false, addEventListener: vi.fn(), removeEventListener: vi.fn() })
  const bridge = await import('../src/bridge/checks')
  const waitingPair = {
    snapshot: {
      coreInstanceId: 'core', streamId: 'stream', cursor: 0, tasks: [],
      session: {
        sessionId: 'S', draftId: 'draft', contentVersion: 0, checkpointVersion: 0,
        presentation: { presentationId: 'waiting', elapsedMs: 0, phase: 'WAITING' },
      },
    },
    visible: { allowedActions: ['EXIT'], reviews: [] },
  }
  vi.mocked(bridge.readCheck).mockResolvedValue(waitingPair as never)
  vi.mocked(bridge.checkItems).mockResolvedValue({ items: [] })
  vi.mocked(bridge.follow).mockReturnValue(new Promise(() => {}))
  vi.mocked(bridge.pendingAnswer).mockResolvedValue(null)
  const setup = (DailyCheck as unknown as { setup: (props: object, context: object) => {
    pulse(): Promise<void>
    pair: { value?: typeof waitingPair }
    elapsed: { value: number }
    connected: { value: boolean }
    canSubmit: { value: boolean }
    lock: { value: string }
  } }).setup
  const page = setup({ ready: true, project: 'P', session: 'S' }, { expose: vi.fn(), emit: vi.fn() })
  page.lock.value = 'NONE'
  await page.pulse()
  expect(page.pair.value?.snapshot.session.presentation.phase).toBe('WAITING')
  expect(page.elapsed.value).toBe(0)
  expect(page.canSubmit.value).toBe(false)
  const reads = vi.mocked(bridge.readCheck).mock.calls.length
  expect(reads).toBe(1)
  await page.pulse()
  expect(vi.mocked(bridge.readCheck).mock.calls.length).toBe(reads + 1)
  expect(page.elapsed.value).toBe(0)
  expect(bridge.present).not.toHaveBeenCalled()
  expect(bridge.clock).not.toHaveBeenCalled()
  expect(bridge.pauseCheck).not.toHaveBeenCalled()
  vi.unstubAllGlobals()
})
