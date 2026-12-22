import { invoke } from '@tauri-apps/api/core'

export type Project = { projectId: string; name: string }
export type GraphEdit = { action: 'NODE' | 'VALID' | 'REVOKED'; src: string; dst: string; importance: number; reason: string }
export type Scope = {
  graph?: {
    nodes: { id: string; label: string; importance: number; fragment: string }[]
    edges: { src: string; dst: string; status: string; reason: string }[]
    cycles: string[]
  }
  scopeVersion: number
  ready: string[]
  pending: string[]
  excluded: string[]
  mastered: number
  total: number
  scopeRef: string
}
export type Material = {
  revisionId: string
  displayName: string
  state: 'QUEUED' | 'SUCCEEDED' | 'PARTIAL' | 'FAILED'
  reason: string | null
}
export type ProjectMaterials = { scope: Scope; materials: Material[] }
export type ImageOrigin = { line: number; index: number }
export type Original = {
  revisionId: string
  displayName: string
  reason: string | null
  nextPage: string | null
  fragments: { fragmentId: string; headingPath: string[]; lineStart: number; lineEnd: number; body: string; imageOrigin?: ImageOrigin | null }[]
}
export type FileDetail = Material & { extension: string; byteCount: number; stage: Material['state'] | 'PROCESSING' }
export type MarkdownImage = { line: number; index: number; state: 'MISSING' | 'PREVIEW_ONLY' | 'RECOGNIZED' | 'UNSUPPORTED' | 'LEGACY' }
export const readMarkdownImages = (projectId: string, revisionId: string) =>
  invoke<MarkdownImage[]>('read_markdown_images', { projectId, revisionId })
export const previewMarkdownImage = (projectId: string, revisionId: string, image: string) =>
  invoke<{ jpeg: string }>('read_markdown_images', { projectId, revisionId, image })
export type RawMarkdown = { text: string; nextOffset: number | null }
export const cancelMaterialImport = (projectId: string, revisionId: string) =>
  invoke<FileDetail>('cancel_material_import', { projectId, revisionId })
export const readFileDetail = (projectId: string, revisionId: string) =>
  invoke<FileDetail>('read_file_detail', { projectId, revisionId })
export const readFileParsed = (projectId: string, revisionId: string, page?: string) =>
  invoke<Original>('read_file_parsed', { projectId, revisionId, page })
export const readFileMarkdown = (projectId: string, revisionId: string, offset: number) =>
  invoke<RawMarkdown>('read_file_markdown_source', { projectId, revisionId, offset })
export const openFileSource = (projectId: string, revisionId: string) =>
  invoke<void>('open_file_source', { projectId, revisionId })
export const renderMaterialPdfPage = (projectId: string, revisionId: string, page: number) =>
  invoke<ArrayBuffer>('render_material_pdf_page', { projectId, revisionId, page })

export type SearchResult = { revisionId: string; displayName: string; fragmentId: string; lineStart: number; lineEnd: number; imageOrigin?: ImageOrigin; snippet: string; score: number; engine: string }
export type SearchMode = 'KEYWORD_ONLY' | 'HYBRID' | 'SEMANTIC_ONLY'
export type MaterialSearch = { scopeVersion: number; mode: SearchMode; engine: string; results: SearchResult[]; gaps: string[] }

export type ProjectFolderSelection = { token: string; path: string }
export const pickProjectFolder = () => invoke<ProjectFolderSelection | null>('pick_project_folder')
export const projectOutputFolder = (projectId: string, open = false) =>
  invoke<string | null>('project_output_folder', { projectId, open })
export const createProject = (name: string, idempotencyKey: string, outputToken?: string) =>
  invoke<Project>('create_project', { name, idempotencyKey, outputToken })

export function summaryOutputMessage(status?: unknown): string {
  if (status === 'SAVED') return '总结已写入项目的「知隙输出」。'
  if (status === 'USER_COPY_PRESERVED') return '已保留你修改的「学习总结.md」。本次版本保存在「知隙输出/导出」。'
  if (status === 'UNAVAILABLE') return '总结已保存在知隙，项目文件夹暂时无法写入。恢复文件夹后可刷新总结状态重试。'
  return ''
}

export const projectMaterials = (projectId: string) =>
  invoke<ProjectMaterials>('project_materials', { projectId })

export const pickMaterial = (projectId: string) =>
  invoke<{ tasks: { taskId: string; revisionId: string }[]; failed: string[] } | null>('pick_material', { projectId })

export const readImportTask = (projectId: string, taskId: string) =>
  invoke<{ state: Material['state']; reason?: string }>('read_import_task', { projectId, taskId })

export const selectScope = (projectId: string, expectedScopeVersion: number, materialRevisionIds: string[], idempotencyKey: string, graphEdit?: GraphEdit) =>
  invoke<Scope>('select_material_scope', { projectId, expectedScopeVersion, materialRevisionIds, idempotencyKey, graphEdit })

export const readOriginal = (projectId: string, revisionId: string, scopeVersion: number, page?: string, fragmentId?: string) =>
  invoke<Original>('read_material_original', { projectId, revisionId, scopeVersion, page, fragmentId })

export const searchMaterials = (projectId: string, scopeVersion: number, query: string, mode: SearchMode = 'KEYWORD_ONLY') =>
  invoke<MaterialSearch>('search_materials', { projectId, scopeVersion, query, mode })

export const markdownImageLabels: Record<MarkdownImage['state'], string> = {
  MISSING: '找不到图片', PREVIEW_ONLY: '图片可预览，内容未提取',
  RECOGNIZED: '文字已提取', UNSUPPORTED: '图片路径、格式或大小不受支持',
  LEGACY: '旧导入未保存图片，请从原位置重新导入',
}

export function materialMessage(error: unknown): string {
  const value = String(error)
  if (value.startsWith('MISSING_PAGES:')) return '缺失或未识别的页码 ' + value.slice(14)
  if (value.startsWith('MARKDOWN_IMAGE_GAPS:')) {
    const items = value.slice('MARKDOWN_IMAGE_GAPS:'.length).split(';')
    const messages = (['MISSING','PREVIEW_ONLY','UNSUPPORTED'] as const).flatMap(state => {
      const lines = [...new Set(items.filter(item => item.endsWith('=' + state)).map(item => item.split('-')[0]))]
      return lines.length ? [markdownImageLabels[state] + '（第 ' + lines.join('、') + ' 行）'] : []
    })
    const extra = items.find(item => item.startsWith('more='))?.slice(5)
    if (extra) messages.push('另有 ' + extra + ' 行图片超出处理上限')
    return messages.join('；') || '部分图片未处理'
  }
  if (value.startsWith('IMAGE_REFERENCES_UNPROCESSED:')) {
    return '图片引用尚未处理，所在行 ' + value.slice(value.indexOf('[') + 1, value.indexOf(']')) + '。请从原位置重新导入以处理图片。'
  }
  const messages: Record<string, string> = {
    INVALID_ARGUMENT: '输入无效，请检查名称或选择。',
    STALE_VERSION: '范围已变化，请刷新项目后重新选择。',
    CONTENT_CONFLICT: '当前操作与已登记的内容不一致，请刷新项目。',
    TASK_STALE: '部分资料尚不能使用，请刷新项目。',
    RESOURCE_NOT_FOUND: '当前项目或范围内没有该资料，请刷新项目。',
    INVALID_FILE_SIZE: '请选择非空且不超过 10,000,000 字节的文件。',
    SOURCE_COPY_MISMATCH: '文件在读取期间发生变化，请重新选择。',
    UNSUPPORTED_FILE_TYPE: '请选择 Markdown、PDF、DOC 或 DOCX。',
    IMPORT_CANCELLED: '已取消解析，原件副本已保留。',
    IMPORT_CANCEL_REQUESTED: '正在停止解析。',
    MINERU_UNAVAILABLE: '本地 MinerU 解析失败，请检查组件和文件后重试。',
    INVALID_UTF8_MARKDOWN: '无法读取文件，请另存为 UTF-8 后导入。',
    EMPTY_OR_INVALID_MARKDOWN: '文件没有可使用的 Markdown 正文。',
    MANAGED_COPY_MISMATCH: '受管副本核验失败，请重新导入。',
    ORIGINAL_NO_DEFAULT_APP: 'Windows 没有为这种文件设置默认应用。请设置后重试。',
    ORIGINAL_OPEN_FAILED: '系统未能打开原件副本，请检查默认应用或本机权限后重试。',
    FILE_NOT_AUTHORIZED: '文件授权已失效，请重新选择。',
    SOURCE_UNAVAILABLE: '无法读取所选文件，请确认它位于本机且未被占用。',
    FOLDER_PICKER_UNAVAILABLE: '无法打开项目文件夹选择器。',
    PROJECT_FOLDER_SELECTION_EXPIRED: '文件夹选择已失效，请重新选择。',
    PROJECT_OUTPUT_UNAVAILABLE: '无法访问项目的输出目录，请检查本机路径和权限。',
    PROJECT_OUTPUT_ALREADY_USED: '这个文件夹的「知隙输出」已被使用，请选择其他文件夹。',
    PROJECT_OUTPUT_BIND_PENDING: '项目已创建，输出目录尚未绑定。请检查目录权限，再点击「创建项目」重试。',
    FILE_PICKER_UNAVAILABLE: '无法打开系统文件选择器。',
    IMPORT_CONFIRMATION_PENDING: '导入结果待确认。再次点击选择文件会先确认本次导入。',
    IMPORT_IN_PROGRESS: '已有文件选择正在进行。',
    PROCESSING_UNAVAILABLE: '处理多次失败，请重新导入。',
  }
  return messages[value] ?? '操作未确认，请刷新项目后重试。'
}
