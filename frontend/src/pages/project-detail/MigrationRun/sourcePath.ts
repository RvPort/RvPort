export function sourcePath(input: string) {
  const path = input.trim().replaceAll('\\', '/')
  if (
    /^[a-z]:/i.test(path) ||
    Array.from(path).some((char) => char.charCodeAt(0) < 32) ||
    path
      .split('/')
      .some(
        (part) => !part.trim() || part === '.' || part === '..' || part.toLowerCase() === '.git'
      )
  )
    return
  return 'source/' + path
}
