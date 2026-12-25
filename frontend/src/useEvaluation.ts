import { ref, onMounted, onUnmounted, computed, watch } from 'vue'
import { api as requestApi, Failure, CapacityRejected, follow, type Session, type Snapshot, type Intent } from './evaluation'

const apiError: Record<number,string> = {
  400: '输入未通过校验，请核对地址、模型及密钥格式。',
  401: '临时身份已失效，请核对上游记录后再决定是否重测。',
  403: '请求来源或会话校验失败，请从本机页面重新进入。',
  409: '计划已变更或重复提交参数不一致，请先核对原任务。',
  429: '当前连接较多，请稍后再查询。',
}

export function useEvaluation(base: string) {
  const storage = base ? 'rl.current.live' : 'rl.current'
  function api<T>(path: string, signal: AbortSignal, key?: string, csrf?: string, body?: string) {
    return requestApi<T>(path, signal, key, csrf, body, base)
  }
  const session = ref<Session>()
  const snapshot = ref<Snapshot>()
  const intent = ref<Intent>()
  const root = ref(''), model = ref(''), secret = ref('')
  const confirmed = ref(false), busy = ref(false), offline = ref(false)
  const message = ref('正在连接本机服务…')
  let controller = new AbortController()
  const errors = computed(() => {
    let valid = false
    try {
      const url = new URL(root.value)
      valid = /^https:\/\/[a-z0-9.-]+\.[a-z][a-z0-9-]*(:[1-9]\d{0,4})?(\/[a-z0-9._~-]+)*\/?$/i.test(root.value)
        && !url.pathname.replace(/\/$/,'').toLowerCase().endsWith('/chat/completions')
        && !root.value.split('/').some(part => part === '.' || part === '..')
    } catch { /* incomplete address */ }
    return {
      root: valid ? '' : '请填写 HTTPS API 根地址，不含凭证、参数或完整调用路径。',
      model: model.value.trim() ? '' : '请输入一个模型 ID。',
      secret: /^[!-~]{1,8192}$/.test(secret.value) ? '' : '请输入不含空格的临时密钥。',
    }
  })
  const invalid = computed(() => Object.values(errors.value).some(Boolean))
  watch([root,model,secret], () => { confirmed.value = false }, { flush:'sync' })

  function save(value: Intent) {
    intent.value = value
    sessionStorage.setItem(storage,JSON.stringify(value))
  }
  function stop() {
    controller.abort()
    secret.value = ''
    confirmed.value = false
  }
  const cancelling = ref(false), cancelNotice = ref('')
  const canCancel = computed(() => {
    const row = snapshot.value
    return !!row && row.taskId === intent.value?.taskId && !row.report &&
      ['QUEUED','CLAIMED'].includes(row.state) &&
      !row.events.some(e => ['sending','first_byte','first_text','terminal'].includes(e.kind))
  })
  async function cancel() {
    const id = intent.value?.taskId
    if (!id || !session.value || !canCancel.value || cancelling.value) return
    const signal = controller.signal
    cancelling.value = true
    cancelNotice.value = ''
    let result: Snapshot | undefined
    try {
      const reply = await api<Snapshot>('tasks/'+id+'/cancel',signal,undefined,session.value.csrf)
      if (reply.taskId === id && Array.isArray(reply.events) && Number.isInteger(reply.cursor)
          && (reply.report?.measurement || reply.state === 'SENDING')) result = reply
    } catch (error) {
      if (signal.aborted) return
      if (error instanceof Failure && [401,403].includes(error.status) && canCancel.value) {
        stop()
        controller = new AbortController()
        cancelling.value = busy.value = false
        snapshot.value = undefined
        cancelNotice.value = '取消未确认，任务可能仍在执行。'
        message.value = apiError[error.status]!
        return
      }
      // 回执丢失或服务版本不匹配时，只查原任务。
    }
    if (signal.aborted) return
    cancelling.value = false
    if (!canCancel.value) return
    if (!result) cancelNotice.value = '取消未确认，任务可能仍在执行并产生费用，请核对原任务。'
    stop()
    controller = new AbortController()
    await observe(result)
  }
  function reset() {
    cancelling.value = false
    cancelNotice.value = ''
    stop()
    controller = new AbortController()
    sessionStorage.removeItem(storage)
    intent.value = undefined
    snapshot.value = undefined
    busy.value = false
    message.value = ''
  }

  async function observe(initial?: Snapshot) {
    const current = intent.value
    if (!current || !session.value) return
    const signal = controller.signal
    busy.value = true
    let next = initial
    try {
      for (let attempt=0; attempt<=3 && !signal.aborted; attempt++) {
        try {
          const row: Snapshot = next ?? await api<Snapshot>(current.taskId ? 'tasks/'+current.taskId : 'submission',signal,current.key)
          next = undefined
          if (signal.aborted) return
          if (current.taskId && row.taskId !== current.taskId) throw new Failure(404)
          const previous = snapshot.value
          if (previous && !row.report && (previous.cursor > row.cursor ||
              (previous.cursor === row.cursor && previous.state === 'CLAIMED' && row.state === 'QUEUED'))) {
            row.state = previous.state
            row.cursor = previous.cursor
            row.events = previous.events
          }
          snapshot.value = row
          current.taskId = row.taskId
          current.cursor = row.cursor
          save(current)
          if (row.report) { message.value = ''; return }
          message.value = '正在跟踪任务进度'
          await follow(row.taskId,row.cursor,session.value.csrf,signal,event => {
            if (signal.aborted) return
            snapshot.value!.events.push(event)
            snapshot.value!.cursor = event.seq
            current.cursor = event.seq
            save(current)
          }, base)
          if (signal.aborted) return
          message.value = '正在核对结果'
          next = await api<Snapshot>('tasks/'+row.taskId, signal)
          if (next.taskId !== row.taskId || !next.report) throw new Failure(0)
          if (!signal.aborted) {
            snapshot.value = next
            save({key:current.key,taskId:row.taskId,cursor:next.cursor})
            message.value=''
          }
          return
        } catch (error) {
          if (signal.aborted) return
          const status = error instanceof Failure ? error.status : 0
          if ([401,403,404].includes(status)) {
            message.value = apiError[status] ?? (current.taskId ? '当前身份无法读取此任务，请核对上游记录。' : '受理未确认，请再次查询，避免重复计费。')
            return
          }
          if (attempt === 3) {
            message.value = apiError[status] ?? '暂时无法核对结果，任务可能仍在执行，请手动查询。'
            return
          }
          message.value = '进度连接中断，任务可能仍在执行，正在重连…'
          const delay = Math.max(2 ** attempt, error instanceof Failure ? error.delay : 0)
          await new Promise<void>(resolve => {
            const timer=setTimeout(resolve,delay*1000)
            signal.addEventListener('abort',()=>{clearTimeout(timer);resolve()},{once:true})
          })
        }
      }
    } finally { if (!signal.aborted) busy.value = false }
  }

  async function submit() {
    if (!session.value || busy.value || intent.value || !confirmed.value || invalid.value) return
    const signal=controller.signal
    const key=crypto.randomUUID()
    busy.value=true
    message.value='正在提交本次计划'
    try {
      save({key,cursor:0})
    } catch {
      intent.value=undefined
      busy.value=false
      confirmed.value=false
      secret.value=''
      message.value='请允许会话存储后重试，本次未发送。'
      return
    }
    let row: Snapshot | undefined
    try {
      const request=api<Snapshot>('tasks',signal,key,session.value.csrf,JSON.stringify({
        version:session.value.version,confirmed:true,
        root:root.value, model:model.value, secret:secret.value,
      }))
      secret.value=''
      row=await request
    } catch (e) {
      if (signal.aborted) return
      if (e instanceof CapacityRejected) {
        reset()
        message.value='执行和等待名额已满，本次未受理、未发送。请稍后重新输入密钥并确认。'
        return
      }
      if (e instanceof Failure && [400,401,403,409].includes(e.status)) {
        reset()
        message.value=apiError[e.status]!
        return
      }
      message.value='受理未确认，正在按原编号查询'
    } finally {
      secret.value=''
      confirmed.value=false
    }
    if (!signal.aborted) await observe(row)
  }

  onMounted(async () => {
    try {
      const config=await api<Session>('session',controller.signal)
      if (config.mode !== 'live' || !config.csrf || !config.prompt || controller.signal.aborted) throw new Error()
      session.value=config
      message.value=''
      const stored=sessionStorage.getItem(storage)
      if (stored) {
        const saved=JSON.parse(stored)
        const uuid=/^[a-f0-9-]{36}$/
        if (!uuid.test(saved.key) || (saved.taskId && !uuid.test(saved.taskId))) throw new Error()
        intent.value={key:saved.key,taskId:saved.taskId,cursor:0}
        await observe()
      }
    } catch { offline.value=true;message.value='本机测评服务不可用' }
  })
  onUnmounted(stop)
  return {cancel,canCancel,cancelling,cancelNotice,session,snapshot,intent,root,model,secret,confirmed,busy,offline,message,errors,invalid,submit,observe,reset}
}
