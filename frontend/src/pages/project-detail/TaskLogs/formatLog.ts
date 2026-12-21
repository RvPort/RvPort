// 执行器每行一个事件，合并输出和各通道都可能带流前缀。
const prefixPattern = /^(?:[ \t]*\[(?:STDOUT|STDERR)\])*[ \t]*/
const tokens = /"(?:[^"\\]|\\.)*"|[{}[\],:]|[^{}\s[\],:"]+/g

function formatLine(line: string) {
  const prefix = line.match(prefixPattern)![0]
  const json = line.slice(prefix.length)
  if (!json.startsWith('{') && !json.startsWith('[')) return line
  try {
    // 只用解析器校验，按原始词法单元输出，保留大整数、重复键和字段顺序。
    JSON.parse(json)
  } catch {
    return line
  }
  let output = prefix
  let indent = ''
  let previous = ''
  for (const [token] of json.matchAll(tokens)) {
    const closing = token === '}' || token === ']'
    const openingBefore = previous === '{' || previous === '['
    if (closing) indent = indent.slice(2)
    if ((openingBefore && !closing) || previous === ',' || (closing && !openingBefore)) {
      output += '\n' + indent
    }
    if (token === '{' || token === '[') {
      // 限制极深嵌套产生的空白，不截断原始事件。
      if (indent.length >= 128) return line
      indent += '  '
    }
    if (token.startsWith('"') && token.includes('\\')) {
      const text: string = JSON.parse(token)
      output += '"' + text.replace(/\r\n?|\n/g, () => '\n' + indent + '  ') + '"'
    } else {
      output += token === ':' ? ': ' : token
    }
    previous = token
  }
  return output
}

export function formatLog(content: string, from: number) {
  const rows: string[] = []
  const numbers: number[] = []
  for (const [index, raw] of content.split('\n').entries()) {
    for (const row of formatLine(raw).split('\n')) {
      rows.push(row)
      numbers.push(from + index)
    }
  }
  return { text: rows.join('\n'), numbers, rows }
}

export function displayLine(view: ReturnType<typeof formatLog>, selected: number, keyword: string) {
  const start = view.numbers.indexOf(selected)
  if (start < 0) return
  if (keyword) {
    const term = keyword.toLowerCase()
    for (let i = start; view.numbers[i] === selected; i++) {
      if (view.rows[i].toLowerCase().includes(term)) return i + 1
    }
  }
  return start + 1
}
