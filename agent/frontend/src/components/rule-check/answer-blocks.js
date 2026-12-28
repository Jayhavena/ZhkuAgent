// V3 只发布纯文本。只识别有明确边界的展示语法，解析不生成 URL、引用、数值或条件。
const cells = line => line.slice(1, -1).split('|').map(cell => cell.trim())
function readTable(lines) {
  if (lines.length < 3 || lines.length > 101 ||
      !lines.every(line => /^\|.+\|$/.test(line) && !line.includes('\\'))) return null
  const [headers, dividers, ...rows] = lines.map(cells)
  if (headers.length < 2 || headers.length > 12 || headers.some(h => !h) ||
      dividers.length !== headers.length || !dividers.every(c => /^:?-{3,}:?$/.test(c)) ||
      rows.some(row => row.length !== headers.length)) return null
  const align = dividers.map(d => d.endsWith(':') ? (d.startsWith(':') ? 'center' : 'right') : 'left')
  return { kind: 'table', headers, rows, align }
}

// 不对看似表格的任意竖线文本做补列、截列或数值转换。
export function answerBlocks(text) {
  const literal = [{ kind: 'plain', text }]
  if (/[<>]|\x60|!\[|\]\(/.test(text)) return literal
  const lines = text.split(/\r?\n/)
  const blocks = []
  let paragraph = []
  function flush() {
    if (paragraph.length) blocks.push({ kind: 'paragraph', text: paragraph.join('\n') })
    paragraph = []
  }
  for (let i = 0; i < lines.length;) {
    const line = lines[i]
    if (!line.trim()) { flush(); i++; continue }
    if (line.includes('|')) {
      flush()
      const start = i++
      while (i < lines.length && lines[i].includes('|')) i++
      const tableBlock = readTable(lines.slice(start, i))
      if (!tableBlock) return literal
      blocks.push(tableBlock)
      continue
    }
    const heading = /^#{2,3} +(\S.*)$/.exec(line)
    const ordered = /^\d+\. +\S/.test(line)
    if (heading) {
      flush()
      blocks.push({ kind: 'heading', text: heading[1] })
    } else if (ordered || /^- +\S/.test(line)) {
      flush()
      const entries = []
      const marker = ordered ? /^(\d+)\. +(\S.*)$/ : /^(-) +(\S.*)$/
      let match
      while ((match = marker.exec(lines[i] || ''))) {
        if (ordered && match[1] !== String(entries.length + 1)) return literal
        entries.push(match[2])
        i++
      }
      if (entries.length < 2) return literal
      blocks.push({ kind: ordered ? 'ol' : 'ul', entries })
      continue
    } else if (/^https?:\/\/[a-z0-9.-]+(?:\/[a-z0-9._~%/?&=+#-]*)?$/i.test(line)) {
      // 模型文本中的独立网址只可展开阅读，不借用原文面板的可信外链权限。
      flush()
      try { blocks.push({ kind: 'address', text: line, host: new URL(line).hostname }) }
      catch { return literal }
    } else paragraph.push(line)
    i++
  }
  flush()
  return blocks.length > 1 || (blocks.length && blocks[0].kind !== 'paragraph') || /\*\*[^*\n]+\*\*/.test(text)
    ? blocks : literal
}
