import { createRenderer, defineComponent, h, nextTick, ref, ssrContextKey, type Component } from 'vue'
import { expect, test, vi } from 'vitest'
import ProjectMaterials from '../src/ProjectMaterials.vue'
import { pickMaterial, projectMaterials, readImportTask } from '../src/bridge/materials'

vi.mock('../src/bridge/materials', () => ({
  projectMaterials: vi.fn(),
  pickMaterial: vi.fn(),
  readImportTask: vi.fn(),
  materialMessage: String,
}))

type Element = { name: string; text?: string; parent?: Element; children: Element[]; props: Record<string, unknown> }
const make = (name: string, text?: string): Element => ({ name, text, children: [], props: {} })
const renderer = createRenderer<Element, Element>({
  createElement: make,
  createText: value => make('#text', value),
  createComment: () => make('#comment'),
  setText: (el, value) => { el.text = value },
  setElementText: (el, value) => { el.text = value },
  parentNode: el => el.parent ?? null,
  nextSibling: el => el.parent?.children[el.parent.children.indexOf(el) + 1] ?? null,
  patchProp: (el, key, _old, value) => { el.props[key] = value },
  insert(el, parent, anchor) {
    el.parent = parent
    const index = anchor ? parent.children.indexOf(anchor) : -1
    parent.children.splice(index < 0 ? parent.children.length : index, 0, el)
  },
  remove(el) {
    if (el.parent) el.parent.children.splice(el.parent.children.indexOf(el), 1)
  },
})

test('an import receipt delivered after switching projects does not poll or update the other project', async () => {
  vi.mocked(projectMaterials).mockResolvedValue({
    scope: { scopeVersion: 0, ready: [], pending: [], excluded: [], mastered: 0, total: 0, scopeRef: 'scope' },
    materials: [],
  })
  type Receipt = Awaited<ReturnType<typeof pickMaterial>>
  let deliver!: (value: Receipt) => void
  vi.mocked(pickMaterial).mockReturnValue(new Promise(resolve => { deliver = resolve }))
  const project = ref({ projectId: 'A', name: 'First project' })
  const container = make('root')
  const component = { ...ProjectMaterials, render: () => h('div') } as Component
  const child = ref<{ $: { setupState: { importMarkdown: () => Promise<void>; message: string } } }>()
  const app = renderer.createApp(defineComponent({
    setup: () => () => h(component, { ref: child, key: project.value.projectId, project: project.value }),
  }))
  app.provide(ssrContextKey, {})
  app.mount(container)
  await Promise.resolve()
  await nextTick()
  const first = child.value!.$.setupState
  const pending = first.importMarkdown()
  expect(pickMaterial).toHaveBeenCalledWith('A')
  project.value = { projectId: 'B', name: 'Second project' }
  await nextTick()
  deliver({ tasks: [{ taskId: 'old-task', revisionId: 'old-revision' }], failed: [] })
  await pending
  await nextTick()
  expect(readImportTask).not.toHaveBeenCalled()
  expect(projectMaterials).toHaveBeenCalledWith('B')
  expect(child.value!.$.setupState.message).toBe('')
  expect(first.message).toBe('')
  app.unmount()
})
