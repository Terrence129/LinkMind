// Only a typed text body or the four allowlisted fields below cross the process boundary.
const clean = (s, limit) => typeof s === 'string' && !s.includes('\0') && s.length <= limit ? s : ''
export const accountId = s => typeof s === 'string' && /^[1-9][0-9]{0,39}$/.test(s) ? s : ''
export const threadId = s => typeof s === 'string' && /^[0-9:_-]{1,128}$/.test(s) ? s : ''

export function content(type, raw) {
  if (typeof raw !== 'string' || raw.length > 1024 * 1024) return null
  let body
  try {
    body = JSON.parse(raw, (key, value, context) => {
      if ((key === 'itemId' || key === 'uid') && typeof value === 'number') return context.source
      return value
    })
  } catch { return null }
  if (type === 8 || type === 77) {
    const id = accountId(body?.itemId)
    if (!id) return {text: '[分享作品信息不完整]', incomplete: true}
    const title = clean(body.content_title, 512)
    const author = accountId(body.uid)
    return {text: '[分享作品 ' + id + ']' + (author ? ' 作者 ' + author : '') + (title ? ' · ' + title : ''),
      share: {id, title, author}}
  }
  if (type===27 && (body?.resource_url || body?.origin_url_list)) return {text:'[图片]',media:'image'}
  if (type !== 7) return null
  const text = clean(body?.text, 16000)
  return text.trim() ? {text} : null
}

export function envelope(a, contact, item) {
  const sender = accountId(item.senderUid)
  const id = accountId(item.msgId)
  const thread = threadId(item.threadId)
  const outgoing = sender === a.uid || sender === a.imUid
  if (!id || !thread || !sender || item.deleted || item.status === 1 || thread !== contact.threadId) return null
  const group = Boolean(contact.groupId)
  if (!group && !outgoing && sender !== contact.uid) return null
  const time = Number(item.createTime)
  if (!Number.isSafeInteger(time) || time <= 0 || time > 1e14) return null
  const fields = content(item.msgType, item.content)
  return {thread, kind: group ? 'group' : 'direct', id, sender, outgoing,
    createdAt: new Date(time < 1e11 ? time * 1000 : time).toISOString(),
    ...(item.referenceInfo ? {reference:item.referenceInfo.refMessageStatus===0
      ? accountId(item.referenceInfo.refMessageId) : ''} : {}),
    ...(fields || {text: '[暂不支持的消息]', incomplete: true})}
}

export function receipt(response) {
  const r = response ?? {}
  const send = clean(r.requestClientId, 128)
  const server = accountId(r.serverMessageId)
  const mismatch = r.echoedClientId != null && r.echoedClientId !== send
  if (!send || mismatch || r.clientMessageId !== send) return {state: 'UNKNOWN'}
  // Keep only correlated protocol codes. Never journal checkMessage, tips or response bodies.
  const codes = {}
  for (const key of ['statusCode', 'checkCode']) if (Number.isSafeInteger(r[key])) codes[key] = r[key]
  if (r.checkCode === 8610) return {state: 'FAILED', send, ...codes, contentRejected: true}
  if (r.statusCode === 3) return {state: 'FAILED', send, ...codes, restricted: r.checkCode===10509}
  if (r.statusCode !== 0 || !server || r.echoedClientId !== send || (r.checkCode && r.checkCode !== 8101))
    return {state: 'UNKNOWN', send, ...codes, pendingReview: r.checkCode === 10502}
  return {state: 'ACCEPTED', send, server, ...codes}
}
