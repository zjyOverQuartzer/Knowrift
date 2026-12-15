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
  answerReceipt: vi.fn(), submitAnswer: vi.fn(),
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
