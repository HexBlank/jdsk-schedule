const crypto = require('node:crypto')
const fs = require('node:fs')
const path = require('node:path')
const zlib = require('node:zlib')
const { now } = require('./db')
const { httpError } = require('./validation')

const ID_ALPHABET = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789'
const ID_PATTERN = /^IMP-\d{6}-[A-Z0-9]{6}$/
const MAX_PAYLOAD_BYTES = 1_800_000
const MAX_PER_USER = 20
const ALLOWED_KINDS = new Set(['course', 'exam', 'manual'])
const ALLOWED_STATUSES = new Set(['error', 'timeout', 'success', 'manual'])

function createDiagnosticsService(db, config) {
  const dir = config.diagnosticsDir
  const retentionDays = Number.isInteger(config.diagnosticsRetentionDays) && config.diagnosticsRetentionDays > 0
    ? config.diagnosticsRetentionDays
    : 14

  function ensureDir() {
    fs.mkdirSync(dir, { recursive: true })
  }

  function safeFilePath(fileName) {
    const resolved = path.resolve(dir, path.basename(fileName))
    const base = path.resolve(dir)
    if (!resolved.startsWith(base + path.sep)) {
      throw httpError(400, 'INVALID_DIAGNOSTIC_ID', '日志编号不合法')
    }
    return resolved
  }

  function removeFile(fileName) {
    if (!fileName) return
    try {
      fs.rmSync(safeFilePath(fileName), { force: true })
    } catch {
      // 忽略磁盘上已不存在的文件
    }
  }

  function generateId(date = new Date()) {
    const yy = String(date.getUTCFullYear()).slice(-2)
    const mm = String(date.getUTCMonth() + 1).padStart(2, '0')
    const dd = String(date.getUTCDate()).padStart(2, '0')
    const bytes = crypto.randomBytes(6)
    let suffix = ''
    for (let i = 0; i < 6; i += 1) {
      suffix += ID_ALPHABET[bytes[i] % ID_ALPHABET.length]
    }
    return `IMP-${yy}${mm}${dd}-${suffix}`
  }

  function pruneExpired() {
    const cutoff = new Date(Date.now() - retentionDays * 24 * 60 * 60 * 1000).toISOString()
    const expired = db.prepare('SELECT id, file_name FROM import_diagnostics WHERE created_at < ?').all(cutoff)
    if (!expired.length) return
    const del = db.prepare('DELETE FROM import_diagnostics WHERE id = ?')
    for (const row of expired) {
      del.run(row.id)
      removeFile(row.file_name)
    }
  }

  function enforceUserQuota(userId) {
    const overflow = db.prepare(`
      SELECT id, file_name FROM import_diagnostics
      WHERE user_id = ?
      ORDER BY created_at DESC
      LIMIT -1 OFFSET ?
    `).all(userId, MAX_PER_USER)
    if (!overflow.length) return
    const del = db.prepare('DELETE FROM import_diagnostics WHERE id = ?')
    for (const row of overflow) {
      del.run(row.id)
      removeFile(row.file_name)
    }
  }

  function formatSummary(row) {
    return {
      id: row.id,
      kind: row.kind,
      status: row.status,
      appVersion: row.app_version,
      errorMessage: row.error_message,
      sizeBytes: row.size_bytes,
      createdAt: row.created_at
    }
  }

  function create(userId, body) {
    if (!body || typeof body !== 'object' || Array.isArray(body)) {
      throw httpError(400, 'INVALID_DIAGNOSTIC', '诊断日志内容格式不正确')
    }
    const serialized = JSON.stringify(body)
    const rawBytes = Buffer.byteLength(serialized, 'utf8')
    if (!rawBytes || rawBytes > MAX_PAYLOAD_BYTES) {
      throw httpError(400, 'DIAGNOSTIC_TOO_LARGE', '诊断日志为空或超过 1.8MB 上限')
    }

    pruneExpired()

    const kindRaw = String(body.kind || 'course').trim().toLowerCase()
    const statusRaw = String(body.status || 'error').trim().toLowerCase()
    const kind = ALLOWED_KINDS.has(kindRaw) ? kindRaw : 'course'
    const status = ALLOWED_STATUSES.has(statusRaw) ? statusRaw : 'error'
    const appVersion = String((body.env && body.env.appVersion) || body.appVersion || '').slice(0, 64)
    const errorMessage = String(body.errorMessage || (body.result && body.result.error) || '').slice(0, 300)

    const timestamp = now()
    let id = generateId()
    for (let attempt = 0; attempt < 5; attempt += 1) {
      const exists = db.prepare('SELECT 1 FROM import_diagnostics WHERE id = ?').get(id)
      if (!exists) break
      id = generateId()
    }
    const fileName = `${id}.json.gz`
    const envelope = JSON.stringify({
      diagnosticId: id,
      receivedAt: timestamp,
      kind,
      status,
      appVersion,
      errorMessage,
      payload: body
    }, null, 2)
    const compressed = zlib.gzipSync(Buffer.from(envelope, 'utf8'))

    ensureDir()
    fs.writeFileSync(safeFilePath(fileName), compressed)

    db.prepare(`
      INSERT INTO import_diagnostics (id, user_id, kind, status, app_version, error_message, file_name, size_bytes, created_at)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
    `).run(id, userId, kind, status, appVersion, errorMessage, fileName, rawBytes, timestamp)

    enforceUserQuota(userId)

    const expiresAt = new Date(Date.now() + retentionDays * 24 * 60 * 60 * 1000).toISOString()
    return {
      id,
      kind,
      status,
      sizeBytes: rawBytes,
      createdAt: timestamp,
      expiresAt
    }
  }

  function listByUser(userId) {
    pruneExpired()
    const rows = db.prepare(`
      SELECT id, kind, status, app_version, error_message, size_bytes, created_at
      FROM import_diagnostics
      WHERE user_id = ?
      ORDER BY created_at DESC
      LIMIT ?
    `).all(userId, MAX_PER_USER)
    return rows.map(formatSummary)
  }

  function deleteByUser(userId, id) {
    const cleanId = String(id || '').trim().toUpperCase()
    if (!ID_PATTERN.test(cleanId)) {
      throw httpError(400, 'INVALID_DIAGNOSTIC_ID', '日志编号格式不正确')
    }
    const row = db.prepare('SELECT id, file_name FROM import_diagnostics WHERE id = ? AND user_id = ?').get(cleanId, userId)
    if (!row) {
      throw httpError(404, 'DIAGNOSTIC_NOT_FOUND', '日志不存在或已删除')
    }
    db.prepare('DELETE FROM import_diagnostics WHERE id = ? AND user_id = ?').run(cleanId, userId)
    removeFile(row.file_name)
  }

  function deleteAllForUser(userId) {
    const rows = db.prepare('SELECT file_name FROM import_diagnostics WHERE user_id = ?').all(userId)
    db.prepare('DELETE FROM import_diagnostics WHERE user_id = ?').run(userId)
    for (const row of rows) removeFile(row.file_name)
  }

  function adminList(limit = 50) {
    pruneExpired()
    const safeLimit = Math.max(1, Math.min(200, Number(limit) || 50))
    const rows = db.prepare(`
      SELECT id, kind, status, app_version, error_message, size_bytes, created_at
      FROM import_diagnostics
      ORDER BY created_at DESC
      LIMIT ?
    `).all(safeLimit)
    return rows.map(formatSummary)
  }

  function adminGet(id) {
    const cleanId = String(id || '').trim().toUpperCase()
    if (!ID_PATTERN.test(cleanId)) {
      throw httpError(400, 'INVALID_DIAGNOSTIC_ID', '日志编号格式不正确')
    }
    const row = db.prepare('SELECT id, file_name FROM import_diagnostics WHERE id = ?').get(cleanId)
    if (!row) {
      throw httpError(404, 'DIAGNOSTIC_NOT_FOUND', '日志不存在或已删除')
    }
    const file = safeFilePath(row.file_name)
    if (!fs.existsSync(file)) {
      throw httpError(404, 'DIAGNOSTIC_FILE_MISSING', '日志文件已不存在')
    }
    const raw = zlib.gunzipSync(fs.readFileSync(file)).toString('utf8')
    return { id: row.id, json: raw }
  }

  function adminDelete(id) {
    const cleanId = String(id || '').trim().toUpperCase()
    if (!ID_PATTERN.test(cleanId)) {
      throw httpError(400, 'INVALID_DIAGNOSTIC_ID', '日志编号格式不正确')
    }
    const row = db.prepare('SELECT id, file_name FROM import_diagnostics WHERE id = ?').get(cleanId)
    if (!row) {
      throw httpError(404, 'DIAGNOSTIC_NOT_FOUND', '日志不存在或已删除')
    }
    db.prepare('DELETE FROM import_diagnostics WHERE id = ?').run(cleanId)
    removeFile(row.file_name)
  }

  return {
    create,
    listByUser,
    deleteByUser,
    deleteAllForUser,
    adminList,
    adminGet,
    adminDelete
  }
}

module.exports = { createDiagnosticsService }
