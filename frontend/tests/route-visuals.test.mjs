import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { gunzipSync } from 'node:zlib'
import { MODE_STYLES, hasNumber, nodeTitle, positionKey, routePoints, segmentPaths, transferNodes } from '../src/routeVisuals.js'

// Exact saved API responses from the user's reproduced routes, never UI demo data.
const response = name => JSON.parse(gunzipSync(readFileSync(new URL(`./fixtures/${name}-screenshot-after.json.gz`, import.meta.url))))
const mixed = response('mixed').data.routes[0]
const water = response('water').data.routes[0]

test('transport specifications use the required colors and distinct rail/air patterns', () => {
  assert.equal(MODE_STYLES.ROAD.color, '#2563EB')
  assert.equal(MODE_STYLES.RAIL.color, '#D97706')
  assert.equal(MODE_STYLES.AIR.color, '#9333EA')
  assert.equal(MODE_STYLES.WATER.color, '#0891B2')
  assert.equal(MODE_STYLES.ROAD.dashArray, undefined)
  assert.equal(MODE_STYLES.WATER.dashArray, undefined)
  assert.notEqual(MODE_STYLES.RAIL.dashArray, MODE_STYLES.AIR.dashArray)
})

test('preserves every returned coordinate and leaves the actual response unchanged', () => {
  const before = JSON.stringify(mixed)
  for (const segment of mixed.segments) assert.deepEqual(segmentPaths(segment), [segment.geometry])
  assert.equal(JSON.stringify(mixed), before)
})

test('never joins across missing coordinates or substitutes a stop-to-stop line', () => {
  const points = water.segments[0].geometry.slice(0, 4)
  assert.equal(points.length, 4)
  assert.deepEqual(segmentPaths({ geometry: [...points.slice(0, 2), null, ...points.slice(2)] }), [points.slice(0, 2), points.slice(2)])
  assert.deepEqual(segmentPaths({ ...water.segments[0], geometry: undefined }), [])
  assert.deepEqual(segmentPaths({ geometry: [points[0]] }), [])
})

test('transfer markers come only from actual transfer segment endpoints', () => {
  const endpoints = new Set(mixed.segments.filter(s => s.mode === 'TRANSFER')
    .flatMap(s => [s.geometry[0], s.geometry.at(-1)]).map(positionKey))
  const nodes = transferNodes(mixed)
  assert.ok(nodes.length > 0)
  assert.equal(new Set(nodes.map(n => positionKey(n.position))).size, nodes.length)
  for (const node of nodes) {
    assert.ok(endpoints.has(positionKey(node.position)))
    for (const link of node.links) assert.equal(mixed.segments[link.segmentIndex].mode, 'TRANSFER')
  }
})

test('missing transfer coordinates cannot produce a replacement marker', () => {
  const partial = structuredClone(mixed)
  for (const segment of partial.segments) if (segment.mode === 'TRANSFER') delete segment.geometry
  assert.deepEqual(transferNodes(partial), [])
})

test('names resolve only from actual stop metadata, otherwise retain backend IDs', () => {
  const stop = mixed.stops.find(s => s.name && s.nodeId)
  assert.equal(nodeTitle(mixed, stop.nodeId, stop.snapped), stop.name)
  const internal = mixed.segments.map(s => s.from).find(id => !mixed.stops.some(s => s.nodeId === id))
  assert.equal(nodeTitle(mixed, internal), internal)
  assert.equal(nodeTitle(mixed, undefined), '')
})

test('reused local node IDs cannot borrow the name of a distant stop', () => {
  const segment = mixed.segments.find(s => s.mode === 'ROAD' && mixed.stops.some(stop => stop.nodeId === s.to
    && positionKey(stop.snapped) !== positionKey(s.geometry.at(-1))))
  assert.ok(segment)
  assert.equal(nodeTitle(mixed, segment.to, segment.geometry.at(-1)), segment.to)
})

test('water dock aliases resolve only when the returned coordinates match exactly', () => {
  const segment = water.segments[0]
  assert.equal(nodeTitle(water, segment.from, segment.geometry[0]), water.stops[0].name)
  assert.equal(nodeTitle(water, segment.to, segment.geometry.at(-1)), water.stops.at(-1).name)
})

test('valid zero metrics are retained, and absent values are not treated as zero', () => {
  assert.equal(hasNumber(0), true)
  for (const missing of [null, undefined, '', NaN, Infinity]) assert.equal(hasNumber(missing), false)
  assert.ok(routePoints(water).length >= water.segments[0].geometry.length)
})
