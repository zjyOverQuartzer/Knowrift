export interface PracticeDiagnostic {
  reason: string
  stage?: string
  batch?: number
  field?: string
  actual?: number
  limit?: number
  item?: number
  accepted?: number
  remaining?: number
  httpStatus?: number
  databaseCode?: number
  location?: string
}

export class PracticeError extends Error {
  constructor(readonly code: string, readonly diagnostic: PracticeDiagnostic) { super(code) }
  override toString() { return this.code }
}

const stages: Record<string, string> = {
  'document-context': '文档理解', 'document-context-save': '保存文档理解进度',
  'point-extract': '正文提取', 'point-save': '保存考点', 'progress-refresh': '刷新已保存进度',
  question: '生成题目', evaluate: '评价回答', follow: '生成追问', correct: '评价补答',
  summary: '生成总结', edit: '保存总结', preview: '读取检验进度', review: '读取回看记录',
  draft: '保存草稿', history: '读取检验历史', insights: '读取学习洞察',
  'interview-start': '生成面试题', 'interview-answer': '评价面试回答',
  'interview-read': '读取面试记录', 'interview-list': '读取面试历史',
  'interview-save': '保存面试', 'interview-end': '结束面试',
  'budget-read': '读取本机预算', 'budget-save': '保存本机预算',
  reassess: '复核评价', 'save-review': '保存复核', 'rollback-review': '撤回复核',
  'retest-question': '生成复测题', 'retest-answer': '评价复测回答',
}

const reasons: Record<string, string> = {
  MODEL_ENVELOPE_INVALID: '服务商的响应不是有效的 JSON',
  MODEL_CHOICES_INVALID: '服务商返回的回复数量不符合要求',
  MODEL_OUTPUT_TRUNCATED: '模型达到输出长度上限，回复被截断',
  MODEL_FINISH_INVALID: '模型回复未正常结束',
  MODEL_CONTENT_EMPTY: '模型没有返回可用文本',
  MODEL_USAGE_INVALID: '服务商返回的请求用量缺失、无效或超限',
  MODEL_JSON_INVALID: '模型正文不是有效的 JSON',
  MODEL_JSON_NOT_OBJECT: '模型正文不是所需的 JSON 对象',
  MODEL_CONTENT_TOO_LONG: '模型正文超过本机允许的长度',
  MODEL_REQUEST_BUILD_FAILED: '无法构造模型请求',
  POINTS_NOT_ARRAY: '模型返回的 points 字段不是考点列表',
  POINT_EVIDENCE_INVALID: '模型引用无法在原文中唯一定位，或与前一条引用重叠、顺序不符',
  POINT_EVIDENCE_NOT_FOUND: '当前段落找不到与模型引用逐字一致的文本',
  POINT_EVIDENCE_AMBIGUOUS: '模型引用在当前段落匹配多处，需要带上更多原文来定位',
  POINT_EVIDENCE_UNUSABLE: '修正后的引用没有可用的正文依据或原问题',
  POINT_REPAIRS_INVALID: '模型返回的引用修正列表或条目编号不符合要求',
  POINT_REPAIR_MISSING: '模型未返回这一项的修正引用',
  POINT_KIND_INVALID: '模型返回了不支持的考点类型',
  POINT_OUT_OF_SOURCE: '考点引用超出当前资料范围',
  INVALID_PRACTICE_POINTS: '本地保存的考点列表格式无效',
  PRACTICE_POINT_INDEX: '找不到请求的考点',
  INTERVIEW_QUESTION_COUNT: '模型没有返回要求的 3 道面试题',
  INTERVIEW_QUESTION_DUPLICATE: '模型返回了重复的面试题',
  INTERVIEW_RECORD_MISSING: '找不到这轮面试的保存记录',
  INTERVIEW_FINISHED: '这轮面试已经结束',
  INTERVIEW_POSITION_CHANGED: '面试作答进度已变化，请重新打开记录',
  SOURCE_FIXTURE_UNAVAILABLE: '当前范围内的资料无法通过完整性或导入状态校验',
  CANONICAL_STALE: '本地进度已变化，请重新打开记录',
  LOCAL_DATABASE_ERROR: '访问本地数据库失败',
  LOCAL_IO_ERROR: '本地文件读写或模型请求发生 I/O 错误',
  SUMMARY_WRITE_FAILED: '无法写入本地总结文件',
  VALIDATION_FAILED: '请求或结果未通过此步骤的校验',
  UNEXPECTED_ERROR: '此步骤发生内部异常',
  LEDGER_INVALID: '本机预留记录不完整或格式无效',
  BUDGET_SETTINGS_INVALID: '本机预算配置格式无效，可重新保存预算',
  ALREADY_RESERVED: '当前请求已预留，未重复扣除本机预算',
  INVALID_RESERVATION: '请求的预算预留参数无效',
  INVALID_BUDGET_LIMIT: '本机预算金额无效，请检查金额和小数位数',
  MODEL_AUTH_REJECTED: 'DeepSeek 拒绝鉴权，请核对 API Key 和权限',
  MODEL_BALANCE_INSUFFICIENT: 'DeepSeek 返回账户余额不足',
  MODEL_REQUEST_REJECTED: 'DeepSeek 拒绝了请求，请核对模型和 API 配置',
  MODEL_RATE_LIMITED: 'DeepSeek 限制了请求频率',
  MODEL_TIMEOUT: '等待 DeepSeek 响应超时，可能已计费',
  MODEL_CONNECTION_FAILED: '无法连接 DeepSeek，请检查网络',
  MODEL_RESPONSE_INVALID: '未收到可用的 DeepSeek 响应',
  BUDGET_EXHAUSTED: '本机预算不足，请在模型设置中调整预算',
  MODEL_PIPE_FAILED: '无法与本机核心服务通信',
  MODEL_SETTINGS_UNAVAILABLE: '本机核心服务未能完成设置操作',
  INVALID_SETTINGS_REQUEST: '本机核心服务拒绝了无效的请求参数',
  PREPARATION_NOT_ADVANCED: '本批完成后，核心返回的进度没有推进，已停止后续请求',
  PREPARATION_UNAVAILABLE: '当前范围没有可继续的语义提取任务',
  PREPARATION_SCOPE_CHANGED: '资料范围已变化，请打开项目的当前资料范围重新确认',
  PREPARATION_ALREADY_RUNNING: '这个资料范围正在后台提取，请在后台任务中查看',
  STALE_CONFIG: '模型配置已变化，请核对后重新确认',
}

export function explainPracticeError(issue: unknown, fallback: string) {
  if (!(issue instanceof PracticeError)) {
    const code = String(issue)
    const reason = Object.hasOwn(reasons, code) ? reasons[code] : undefined
    return reason ? `${reason}（${code}）。` : fallback
  }
  const { reason, stage, batch, field, actual, limit, item, accepted, remaining, httpStatus, databaseCode, location } = issue.diagnostic
  const label = stage && Object.hasOwn(stages, stage) ? stages[stage] : ''
  const fieldName = field ? ` ${field} ` : '所需'
  const cause = reason === 'FIELD_MISSING' ? `模型回复缺少${fieldName}字段`
    : reason === 'FIELD_NOT_TEXT' ? `模型回复的${fieldName}字段应为文本`
    : reason === 'FIELD_EMPTY' ? `模型回复的${fieldName}字段为空`
    : reason === 'FIELD_TOO_LONG' ? `模型回复的${fieldName}字段有 ${actual} 个字符单位，上限为 ${limit}`
    : reason === 'PROMPT_TOO_LARGE' ? `请求有 ${actual} 字节，超过 ${limit} 字节上限，尚未发送`
    : Object.hasOwn(reasons, reason) ? reasons[reason] : '此步骤未完成'
  const info = [reason, httpStatus && `HTTP ${httpStatus}`, databaseCode && `SQLite ${databaseCode}`, location]
    .filter(Boolean).join(' · ')
  const checkpoint = remaining ? `本段已保留 ${accepted ?? 0} 个考点，继续时只修正剩余 ${remaining} 项引用。` : ''
  return `${label ? label + (batch ? `第 ${batch} ${stage?.startsWith('document') ? '节' : '段'}` : '') + '失败。' : ''}${item ? `第 ${item} 项，` : ''}${cause}（${info}）。${checkpoint}`
}
