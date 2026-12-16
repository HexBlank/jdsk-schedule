const Fastify = require('fastify')
const crypto = require('node:crypto')
const fs = require('node:fs')
const path = require('node:path')
const cors = require('@fastify/cors')
const helmet = require('@fastify/helmet')
const jwt = require('@fastify/jwt')
const rateLimit = require('@fastify/rate-limit')
const { ensureUser, migrateLegacyDeviceUser } = require('./db')
const { createScheduleService } = require('./schedule-service')
const { createCoupleService } = require('./couple-service')
const { createDiagnosticsService } = require('./diagnostics-service')
const { createDeviceAuth } = require('./device-auth')
const { httpError } = require('./validation')
const parser = require('./eams-parser')

function buildApp({ config, db, logger = true } = {}) {
  const app = Fastify({
    logger: logger ? { level: config.logLevel } : false,
    trustProxy: config.trustProxy,
    bodyLimit: 2 * 1024 * 1024
  })
  const schedules = createScheduleService(db, config)
  const couples = createCoupleService(db, schedules)
  const diagnostics = createDiagnosticsService(db, config)
  const deviceAuth = createDeviceAuth(config)

  app.register(helmet, { contentSecurityPolicy: false })
  // CORS：默认保持收紧（不返回 Access-Control-Allow-Origin），
  // 配置了 SITE_ORIGINS（官网域名）后仅对这些来源放开。
  // 注意：公开接口（/app/release.json、APK 下载、导出脚本）不含凭据，放开无安全风险；
  // 所有 /api/v1/* 接口仍要求 Authorization 头，不受影响。
  app.register(cors, config.siteOrigins.length > 0
    ? { origin: config.siteOrigins }
    : { origin: false })
  app.register(rateLimit, { max: 120, timeWindow: '1 minute' })
  app.register(jwt, { secret: config.jwtSecret })

  app.decorate('authenticate', async function authenticate(request) {
    try {
      await request.jwtVerify()
    } catch {
      throw httpError(401, 'UNAUTHORIZED', '登录状态已过期')
    }
    request.userRecord = ensureUser(db, request.user.openid)
  })

  // 管理员诊断日志鉴权：未配置 DIAGNOSTICS_ADMIN_TOKEN 时直接返回 404，不暴露接口。
  app.decorate('authenticateDiagnosticsAdmin', async function authenticateDiagnosticsAdmin(request) {
    const expected = config.diagnosticsAdminToken
    if (!expected) throw httpError(404, 'NOT_FOUND', '接口不存在')
    const authHeader = String((request.headers && request.headers.authorization) || '')
    const bearer = authHeader.toLowerCase().startsWith('bearer ') ? authHeader.slice(7).trim() : ''
    const headerToken = String((request.headers && request.headers['x-diagnostics-token']) || '').trim()
    const queryToken = String((request.query && request.query.token) || '').trim()
    const provided = bearer || headerToken || queryToken
    const expectedBuf = Buffer.from(expected, 'utf8')
    const providedBuf = Buffer.from(provided, 'utf8')
    if (providedBuf.length !== expectedBuf.length || !crypto.timingSafeEqual(providedBuf, expectedBuf)) {
      throw httpError(401, 'UNAUTHORIZED', '管理凭据无效')
    }
  })

  app.get('/healthz', async () => ({ ok: true, service: 'zhusijiao-api' }))

  // 教务辅助功能开关：默认全部开启（读取 .env 中 EAMS_* 配置），
  // 也可在 APP_FILES_DIR/eams-automation.json 中显式设为 false 实时热关停，无需重启服务。
  app.get('/app/eams-automation.json', async (request, reply) => {
    reply.header('Cache-Control', 'no-store')
    let flags
    try {
      const filename = path.join(config.appFilesDir, 'eams-automation.json')
      flags = JSON.parse(await fs.promises.readFile(filename, 'utf8'))
    } catch {
      flags = null
    }
    return {
      autoRefresh: typeof flags?.autoRefresh === 'boolean' ? flags.autoRefresh : config.eamsAutoRefresh,
      autoLogin: typeof flags?.autoLogin === 'boolean' ? flags.autoLogin : config.eamsAutoLogin,
      freeClassrooms: typeof flags?.freeClassrooms === 'boolean' ? flags.freeClassrooms : config.eamsFreeClassrooms
    }
  })

  app.get('/tools/schedule-export.user.js', async (request, reply) => {
    const filename = path.resolve(__dirname, '../scripts/schedule-export.user.js')
    reply.header('Cache-Control', 'public, max-age=300')
    reply.type('application/javascript; charset=utf-8')
    return reply.send(fs.createReadStream(filename))
  })

  // 应用更新分发：release.json 与 APK 都放在 APP_FILES_DIR（默认 backend/public/app）。
  // 发布新版本 = 把 APK 丢进该目录 + 更新 release.json；App 端设置页/启动时检查这里。
  const apkNamePattern = /^[\w.-]+\.apk$/i
  app.get('/app/release.json', async (request, reply) => {
    const file = path.join(config.appFilesDir, 'release.json')
    if (!fs.existsSync(file)) throw httpError(404, 'RELEASE_NOT_FOUND', '暂无发布信息')
    reply.header('Cache-Control', 'public, max-age=60')
    reply.type('application/json; charset=utf-8')
    return reply.send(fs.createReadStream(file))
  })

  app.get('/app/download/:file', async (request, reply) => {
    const name = String((request.params && request.params.file) || '')
    if (!apkNamePattern.test(name)) throw httpError(400, 'INVALID_FILE', '文件名不合法')
    const file = path.join(config.appFilesDir, name)
    if (!fs.existsSync(file)) throw httpError(404, 'APK_NOT_FOUND', '安装包不存在，请稍后再试')
    reply.header('Cache-Control', 'public, max-age=3600')
    reply.header('Content-Disposition', `attachment; filename="${name}"`)
    reply.type('application/vnd.android.package-archive')
    return reply.send(fs.createReadStream(file))
  })

  // 多更新通道：backend/public/app/ch/<通道名>/release.json + 同目录 APK 下载。
  // 通道名只允许字母数字下划线横线（拒绝路径穿越）；正式版仍走 /app/release.json。
  // 通道里的 release.json 也可以用 downloadUrl 指向任意外部 APK 地址（如 GitHub Release）。
  const channelPattern = /^[\w-]{1,32}$/
  app.get('/app/ch/:channel/release.json', async (request, reply) => {
    const channel = String(request.params.channel || '')
    if (!channelPattern.test(channel)) throw httpError(400, 'INVALID_CHANNEL', '更新通道不合法')
    const file = path.join(config.appFilesDir, 'ch', channel, 'release.json')
    if (!fs.existsSync(file)) throw httpError(404, 'RELEASE_NOT_FOUND', '该通道暂无发布信息')
    reply.header('Cache-Control', 'public, max-age=60')
    reply.type('application/json; charset=utf-8')
    return reply.send(fs.createReadStream(file))
  })

  app.get('/app/ch/:channel/download/:file', async (request, reply) => {
    const channel = String(request.params.channel || '')
    if (!channelPattern.test(channel)) throw httpError(400, 'INVALID_CHANNEL', '更新通道不合法')
    const name = String((request.params && request.params.file) || '')
    if (!apkNamePattern.test(name)) throw httpError(400, 'INVALID_FILE', '文件名不合法')
    const file = path.join(config.appFilesDir, 'ch', channel, name)
    if (!fs.existsSync(file)) throw httpError(404, 'APK_NOT_FOUND', '安装包不存在，请稍后再试')
    reply.header('Cache-Control', 'public, max-age=3600')
    reply.header('Content-Disposition', `attachment; filename="${name}"`)
    reply.type('application/vnd.android.package-archive')
    return reply.send(fs.createReadStream(file))
  })

  // 匿名设备登录：客户端稳定的设备 id 换取 30 天 JWT，无需账号密码。
  // openid 是 users 表的身份列，取值形如 app:v2:<hmac>，schedules 与权限规则据此关联。
  app.post('/api/v1/auth/device', {
    config: { rateLimit: { max: 30, timeWindow: '1 minute' } }
  }, async (request) => {
    const identity = deviceAuth.resolveOpenid(request.body && request.body.deviceId)
    ensureUser(db, identity.openid)
    migrateLegacyDeviceUser(db, identity.legacyOpenid, identity.openid)
    return {
      token: app.jwt.sign({ openid: identity.openid }, { expiresIn: '30d' })
    }
  })

  app.post('/api/v1/auth/dev', async (request) => {
    if (!config.enableDevAuth || config.nodeEnv === 'production') {
      throw httpError(404, 'NOT_FOUND', '接口不存在')
    }
    const openid = String((request.body && request.body.openid) || 'dev-user').slice(0, 64)
    ensureUser(db, openid)
    return { token: app.jwt.sign({ openid }, { expiresIn: '30d' }) }
  })

  app.get('/api/v1/schedules', { preHandler: app.authenticate }, async (request) => ({
    schedules: schedules.list(request.userRecord.id)
  }))

  app.get('/api/v1/schedules/:id', { preHandler: app.authenticate }, async (request) => ({
    schedule: schedules.get(request.userRecord.id, request.params.id)
  }))

  app.post('/api/v1/schedules', { preHandler: app.authenticate }, async (request, reply) => {
    const schedule = schedules.save(request.userRecord.id, null, request.body)
    reply.code(201)
    return { schedule }
  })

  app.put('/api/v1/schedules/:id', { preHandler: app.authenticate }, async (request) => ({
    schedule: schedules.save(request.userRecord.id, request.params.id, request.body)
  }))

  app.delete('/api/v1/schedules/:id', { preHandler: app.authenticate }, async (request, reply) => {
    schedules.remove(request.userRecord.id, request.params.id)
    reply.code(204).send()
  })

  app.post('/api/v1/schedules/:id/adjustments', { preHandler: app.authenticate }, async (request, reply) => {
    const schedule = schedules.createAdjustment(
      request.userRecord.id, request.params.id, request.body, request.body && request.body._expectedRevision
    )
    reply.code(201)
    return { schedule }
  })

  app.put('/api/v1/schedules/:id/adjustments/:adjustmentId', { preHandler: app.authenticate }, async (request) => ({
    schedule: schedules.updateAdjustment(
      request.userRecord.id,
      request.params.id,
      request.params.adjustmentId,
      request.body,
      request.body && request.body._expectedRevision
    )
  }))

  app.delete('/api/v1/schedules/:id/adjustments/:adjustmentId', { preHandler: app.authenticate }, async (request) => ({
    schedule: schedules.removeAdjustment(
      request.userRecord.id,
      request.params.id,
      request.params.adjustmentId,
      request.query && request.query.revision
    )
  }))

  app.post('/api/v1/schedules/:id/holidays', { preHandler: app.authenticate }, async (request, reply) => {
    const schedule = schedules.createHoliday(
      request.userRecord.id, request.params.id, request.body, request.body && request.body._expectedRevision
    )
    reply.code(201)
    return { schedule }
  })

  app.delete('/api/v1/schedules/:id/holidays/:holidayId', { preHandler: app.authenticate }, async (request) => ({
    schedule: schedules.removeHoliday(
      request.userRecord.id,
      request.params.id,
      request.params.holidayId,
      request.query && request.query.revision
    )
  }))

  app.post('/api/v1/schedules/:id/makeups', { preHandler: app.authenticate }, async (request, reply) => {
    const schedule = schedules.createMakeup(
      request.userRecord.id, request.params.id, request.body, request.body && request.body._expectedRevision
    )
    reply.code(201)
    return { schedule }
  })

  app.delete('/api/v1/schedules/:id/makeups/:makeupId', { preHandler: app.authenticate }, async (request) => ({
    schedule: schedules.removeMakeup(
      request.userRecord.id,
      request.params.id,
      request.params.makeupId,
      request.query && request.query.revision
    )
  }))

  app.post('/api/v1/share/preview', {
    preHandler: app.authenticate,
    config: { rateLimit: { max: 30, timeWindow: '1 minute' } }
  }, async (request) => ({
    schedule: schedules.preview(request.userRecord.id, request.body && request.body.code)
  }))

  app.post('/api/v1/share/join', { preHandler: app.authenticate }, async (request) => ({
    schedule: schedules.join(request.userRecord.id, request.body && request.body.code)
  }))

  app.post('/api/v1/schedules/:id/share-code', { preHandler: app.authenticate }, async (request) => (
    schedules.rotateCode(request.userRecord.id, request.params.id)
  ))

  app.put('/api/v1/schedules/:id/course-colors', { preHandler: app.authenticate }, async (request) => ({
    schedule: schedules.setCourseColors(
      request.userRecord.id, request.params.id, request.body, request.body && request.body._expectedRevision
    )
  }))

  app.get('/api/v1/schedules/:id/status', { preHandler: app.authenticate }, async (request) => ({
    status: schedules.status(request.userRecord.id, request.params.id)
  }))

  app.delete('/api/v1/schedules/:id/membership', { preHandler: app.authenticate }, async (request, reply) => {
    schedules.leave(request.userRecord.id, request.params.id)
    reply.code(204).send()
  })

  // ===== 情侣课表 =====
  app.get('/api/v1/couple', { preHandler: app.authenticate }, async (request) => ({
    couple: couples.view(request.userRecord.id)
  }))

  app.post('/api/v1/couple/invites', {
    preHandler: app.authenticate,
    config: { rateLimit: { max: 10, timeWindow: '1 minute' } }
  }, async (request, reply) => {
    const invite = couples.createInvite(request.userRecord.id)
    reply.code(201)
    return { invite }
  })

  app.post('/api/v1/couple/accept', {
    preHandler: app.authenticate,
    config: { rateLimit: { max: 10, timeWindow: '1 minute' } }
  }, async (request) => ({
    couple: couples.accept(request.userRecord.id, request.body && request.body.code)
  }))

  app.get('/api/v1/couple/partner-schedule', { preHandler: app.authenticate }, async (request) => ({
    schedule: couples.partnerSchedule(request.userRecord.id)
  }))

  app.put('/api/v1/couple/current-schedule', { preHandler: app.authenticate }, async (request) => ({
    couple: couples.setCurrentSchedule(request.userRecord.id, request.body && request.body.scheduleId)
  }))

  app.put('/api/v1/couple/members/:who', { preHandler: app.authenticate }, async (request) => ({
    couple: couples.updateMember(request.userRecord.id, request.params.who, request.body)
  }))

  app.delete('/api/v1/couple', { preHandler: app.authenticate }, async (request, reply) => {
    couples.unbind(request.userRecord.id)
    reply.code(204).send()
  })

  app.delete('/api/v1/me', { preHandler: app.authenticate }, async (request, reply) => {
    diagnostics.deleteAllForUser(request.userRecord.id)
    db.prepare('DELETE FROM users WHERE id = ?').run(request.userRecord.id)
    reply.code(204).send()
  })

  // 教务导入诊断日志：用户主动上报用于排查，返回唯一编号，且支持用户随时删除。
  app.post('/api/v1/diagnostics/eams-import', {
    preHandler: app.authenticate,
    config: { rateLimit: { max: 10, timeWindow: '1 minute' } }
  }, async (request, reply) => {
    const diagnostic = diagnostics.create(request.userRecord.id, request.body)
    reply.code(201).send({ diagnostic })
  })

  app.get('/api/v1/diagnostics/eams-import', { preHandler: app.authenticate }, async (request) => ({
    diagnostics: diagnostics.listByUser(request.userRecord.id)
  }))

  app.delete('/api/v1/diagnostics/eams-import/:id', { preHandler: app.authenticate }, async (request, reply) => {
    diagnostics.deleteByUser(request.userRecord.id, request.params.id)
    reply.code(204).send()
  })

  // 管理员查看/下载/删除诊断日志（需 DIAGNOSTICS_ADMIN_TOKEN）。
  app.get('/api/v1/admin/diagnostics/eams-import', {
    preHandler: app.authenticateDiagnosticsAdmin
  }, async (request) => ({
    diagnostics: diagnostics.adminList(request.query && request.query.limit)
  }))

  app.get('/api/v1/admin/diagnostics/eams-import/:id', {
    preHandler: app.authenticateDiagnosticsAdmin
  }, async (request, reply) => {
    const item = diagnostics.adminGet(request.params.id)
    reply.header('Cache-Control', 'no-store')
    if (String((request.query && request.query.download) || '') === '1') {
      reply.header('Content-Disposition', `attachment; filename="${item.id}.json"`)
    }
    reply.type('application/json; charset=utf-8')
    return reply.send(item.json)
  })

  app.delete('/api/v1/admin/diagnostics/eams-import/:id', {
    preHandler: app.authenticateDiagnosticsAdmin
  }, async (request, reply) => {
    diagnostics.adminDelete(request.params.id)
    reply.code(204).send()
  })

  app.post('/api/v1/imports/parse', { preHandler: app.authenticate }, async (request) => {
    const content = request.body && request.body.content
    if (typeof content !== 'string' || !content.trim() || content.length > 1_800_000) {
      throw httpError(400, 'INVALID_IMPORT', '导入内容为空或超过 1.8MB')
    }
    try {
      return { schedule: parser.parseImportContent(content) }
    } catch (error) {
      throw httpError(400, 'IMPORT_PARSE_FAILED', error.message || '课表解析失败')
    }
  })

  app.setNotFoundHandler(async () => {
    throw httpError(404, 'NOT_FOUND', '接口不存在')
  })

  app.setErrorHandler((error, request, reply) => {
    const statusCode = error.statusCode && error.statusCode >= 400 ? error.statusCode : 500
    if (statusCode >= 500) request.log.error(error)
    reply.code(statusCode).send({
      error: {
        code: error.code || 'INTERNAL_ERROR',
        message: statusCode >= 500 ? '服务器暂时开小差了' : error.message
      }
    })
  })

  app.addHook('onClose', async () => db.close())
  return app
}

module.exports = { buildApp }
