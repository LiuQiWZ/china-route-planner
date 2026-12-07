// Presentation helpers read the returned route only; they never complete geometry.
export const MODE_STYLES = {
  ROAD: { name: '公路', color: '#2563EB', dashArray: undefined, lineName: '实线' },
  RAIL: { name: '铁路', color: '#D97706', dashArray: '8 5', lineName: '虚线' },
  AIR: { name: '航空', color: '#9333EA', dashArray: '10 5 2 5', lineName: '点划线' },
  WATER: { name: '水路', color: '#0891B2', dashArray: undefined, lineName: '实线' },
  TRANSFER: { name: '换乘', color: '#64748B', dashArray: '2 5', lineName: '短虚线' },
}

export const modeStyle = mode => MODE_STYLES[mode] || { name: mode || '未返回方式', color: '#64748B' }
export const hasNumber = value => typeof value === 'number' && Number.isFinite(value)
export const validPosition = p => p && hasNumber(p.lon) && hasNumber(p.lat) && Math.abs(p.lon) <= 180 && Math.abs(p.lat) <= 90
export const positionKey = p => `${p.lon},${p.lat}`

export function segmentPaths(segment) {
  const paths = []
  let run = []
  for (const point of Array.isArray(segment?.geometry) ? segment.geometry : []) {
    if (validPosition(point)) run.push(point)
    else {
      if (run.length >= 2) paths.push(run)
      run = []
    }
  }
  if (run.length >= 2) paths.push(run)
  return paths
}

function matchingStop(route, id, position) {
  if (!validPosition(position)) return undefined
  const matches = (route?.stops || []).filter(stop => validPosition(stop.snapped)
    && positionKey(stop.snapped) === positionKey(position))
  return matches.find(stop => stop.nodeId === id) || (matches.length === 1 ? matches[0] : undefined)
}

export function nodeTitle(route, id, position) {
  if (!id) return ''
  // Road connector subrequests may reuse local IDs at different coordinates.
  return matchingStop(route, id, position)?.name || id
}

export function transferNodes(route) {
  const nodes = new Map()
  const segments = route?.segments || []
  function add(position, link) {
    if (!validPosition(position)) return
    const key = positionKey(position)
    if (!nodes.has(key)) nodes.set(key, { position, links: [] })
    const links = nodes.get(key).links
    if (!links.some(item => item.segmentIndex === link.segmentIndex && item.nodeId === link.nodeId)) links.push(link)
  }
  segments.forEach((segment, index) => {
    const previous = segments[index - 1], next = segments[index + 1]
    if (segment.mode === 'TRANSFER') {
      const fromMode = previous?.mode !== 'TRANSFER' && previous?.mode || matchingStop(route, segment.from, segment.geometry?.[0])?.mode
      const toMode = next?.mode !== 'TRANSFER' && next?.mode || matchingStop(route, segment.to, segment.geometry?.at(-1))?.mode
      const link = { segmentIndex: index, segment, fromMode, toMode, explicit: true }
      add(segment.geometry?.[0], { ...link, nodeId: segment.from })
      add(segment.geometry?.at(-1), { ...link, nodeId: segment.to })
    } else if (previous?.mode && segment.mode && previous.mode !== 'TRANSFER' && previous.mode !== segment.mode
        && validPosition(previous.geometry?.at(-1)) && validPosition(segment.geometry?.[0])
        && positionKey(previous.geometry.at(-1)) === positionKey(segment.geometry[0])) {
      // A shared returned coordinate is a real mode boundary, not an invented link.
      add(segment.geometry[0], { segmentIndex: index, fromMode: previous.mode, toMode: segment.mode,
        nodeId: previous.to === segment.from ? segment.from : undefined,
        fromId: previous.to, toId: segment.from, explicit: false })
    }
  })
  return [...nodes.values()]
}

export function routePoints(route) {
  return [
    ...(route?.segments || []).flatMap(segment => segmentPaths(segment).flat()),
    ...(route?.stops || []).flatMap(stop => stop.mode === 'WATER' ? [stop.snapped] : [stop.requested, stop.snapped]),
  ].filter(validPosition)
}
