import { CarFront, Plane, Ship, TrainFront, ArrowLeftRight } from '@lucide/vue'
import { MODE_STYLES } from './routeVisuals'

export const MODES = {
  ROAD: { ...MODE_STYLES.ROAD, icon: CarFront },
  RAIL: { ...MODE_STYLES.RAIL, icon: TrainFront },
  AIR: { ...MODE_STYLES.AIR, icon: Plane },
  WATER: { ...MODE_STYLES.WATER, icon: Ship },
  TRANSFER: { ...MODE_STYLES.TRANSFER, icon: ArrowLeftRight },
}
export const TRANSPORT = Object.keys(MODES).filter(mode => mode !== 'TRANSFER')
export const OBJECTIVES = {
  FASTEST: '时间优先', SHORTEST: '距离优先', CHEAPEST: '费用优先',
  LOW_CARBON: '低碳优先', LOW_RISK: '风险优先', BALANCED: '综合评分', CUSTOM: '自定义权重',
}
export const DEMOS = {
  ROAD: [['rd-sh', '上海'], ['rd-nj', '南京'], ['rd-wh', '武汉']],
  RAIL: [['rl-sh', '上海站'], ['rl-nj', '南京站'], ['rl-bj', '北京站']],
  AIR: [['ar-sh', '上海机场'], ['ar-wh', '武汉机场'], ['ar-cd', '成都机场']],
  WATER: [['wt-sh', '上海港'], ['wt-wh', '武汉港'], ['wt-cq', '重庆港']],
  MIXED: [['rd-sh', '上海', 'ROAD'], ['rl-nj', '南京站', 'RAIL'], ['ar-cq', '重庆机场', 'AIR']],
}

export async function api(path, options) {
  const response = await fetch(path, options)
  if (!response.ok) {
    const error = await response.json().catch(() => ({}))
    throw new Error(error.message || `请求失败（${response.status}）`)
  }
  return response.json()
}

export function stopTitle(index, total) {
  return index === 0 ? '起点' : index === total - 1 ? '终点' : '途经点 ' + index
}

export function coordText(position, digits = 5) {
  return `${position.lon.toFixed(digits)}, ${position.lat.toFixed(digits)}`
}

export function readPoint(input) {
  const match = input.trim().match(/^(-?(?:\d+(?:\.\d*)?|\.\d+))\s*[,，]\s*(-?(?:\d+(?:\.\d*)?|\.\d+))$/)
  if (!match) return null
  const [, x, y] = match
  const lon = Number(x), lat = Number(y)
  return Math.abs(lon) <= 180 && Math.abs(lat) <= 90 ? { lon, lat } : null
}

export const count = (value, digits = 0) => new Intl.NumberFormat('zh-CN', { maximumFractionDigits: digits }).format(value)

export function duration(minutes) {
  const rounded = Math.round(minutes)
  const hours = Math.floor(rounded / 60)
  return hours ? `${count(hours)} 小时 ${rounded % 60} 分` : `${rounded} 分钟`
}

export function download(name, data, type = 'application/json') {
  const url = URL.createObjectURL(new Blob([JSON.stringify(data, null, 2)], { type }))
  const link = document.createElement('a')
  link.href = url
  link.download = name
  link.click()
  window.setTimeout(() => URL.revokeObjectURL(url), 1000)
}

export function routeGeoJson(route, dataset) {
  return {
    type: 'FeatureCollection',
    features: route.segments.map(({ geometry, ...segment }) => ({
      type: 'Feature',
      properties: { ...segment, dataset },
      geometry: { type: 'LineString', coordinates: geometry.map(p => [p.lon, p.lat]) },
    })),
  }
}

export function areaFeatures(document) {
  const features = document?.type === 'FeatureCollection' ? document.features
    : document?.type === 'Feature' ? [document] : [{ geometry: document }]
  if (!Array.isArray(features)) throw new Error('GeoJSON 缺少 features 数组')
  const result = []
  for (const { geometry, properties } of features) {
    const polygons = geometry?.type === 'Polygon' ? [geometry.coordinates]
      : geometry?.type === 'MultiPolygon' ? geometry.coordinates : null
    if (!Array.isArray(polygons) || !polygons.length) throw new Error('仅支持 GeoJSON Polygon 或 MultiPolygon')
    for (const rings of polygons) {
      if (!Array.isArray(rings) || !rings.length || rings.some(ring => !Array.isArray(ring) || ring.length < 3 ||
        ring.some(p => !Array.isArray(p) || p.length !== 2 || !p.every(Number.isFinite) ||
          Math.abs(p[0]) > 180 || Math.abs(p[1]) > 90))) {
        throw new Error('多边形至少需要三个有效的 WGS84 经纬度顶点')
      }
      result.push({ name: String(properties?.name || '').slice(0, 80), rings,
        policy: properties?.policy === 'PENALIZE' ? 'PENALIZE' : 'BLOCK', modes: [], penalty: 150 })
    }
  }
  if (!result.length) throw new Error('文件中没有可导入的多边形')
  return result
}
