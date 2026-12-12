export async function api(path, data) {
  const options = data === undefined ? {} : {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(data)
  }
  let response
  try {
    response = await fetch(path, { cache: 'no-store', ...options })
  } catch {
    throw new Error('无法连接本机评测服务，请检查服务后重试。')
  }
  const payload = await response.json().catch(() => null)
  if (!response.ok) throw new Error(payload?.error || '请求失败，状态码 ' + response.status)
  if (payload == null) throw new Error('评测服务返回了无法解析的数据。')
  return payload
}
