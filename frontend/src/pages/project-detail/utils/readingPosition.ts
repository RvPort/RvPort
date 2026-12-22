export function rememberReadingPosition(trigger: HTMLElement) {
  const positions: [HTMLElement, number][] = []
  for (let node = trigger.parentElement; node; node = node.parentElement) {
    if (
      node.scrollTop ||
      (node.scrollHeight > node.clientHeight &&
        /^(auto|scroll)$/.test(getComputedStyle(node).overflowY))
    ) {
      positions.push([node, node.scrollTop])
    }
  }
  return () => {
    for (const [node, top] of positions) node.scrollTop = top
    if (trigger.isConnected) trigger.focus({ preventScroll: true })
  }
}
