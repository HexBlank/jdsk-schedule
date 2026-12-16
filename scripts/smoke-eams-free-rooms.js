// 验证筛选接口、校区参数和故障重试边界。
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const vm = require('node:vm')

const source = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/eams-free-rooms.js'), 'utf8')
const page = 'https://webvpn.hstc.edu.cn/https/proxy/eams/homeExt.action'
const formPage = new URL('classroom/apply/free.action', page)
const resultPage = new URL('classroom/apply/free!search.action', page)
const time = { date: '2026-12-10', start: '09:00', end: '10:00' }

function fixture({
  formStatuses = [200],
  projectMissing = false,
  prepareSucceeds = true,
  resultStatus = 200,
  formAction = '/eams/classroom/apply/free!search.action',
  resultPages = [{ rows: ['101'] }]
} = {}) {
  const requests = []
  const events = []
  const select = (id, textContent) => ({ value: '', options: [{ value: '', textContent: '全部' }, { value: id, textContent }] })
  const fields = {
    'classroom.campus.id': select('10', '东区'),
    'classroom.building.id': select('20', '一教'),
    'classroom.type.id': select('30', '普通教室'),
    'cycleTime.dateBegin': { value: '' },
    'cycleTime.dateEnd': { value: '' },
    timeBegin: { value: '' },
    timeEnd: { value: '' },
    token: { value: '测试隐藏字段' }
  }
  const form = {
    method: 'post',
    getAttribute: name => name === 'action' ? formAction : null,
    elements: { namedItem: name => fields[name] }
  }
  const labels = ['名称', '校区', '教学楼', '教室设备配置', '容量']
  function grid({ rows, range, next, floor }) {
    const headers = floor == null ? labels : [...labels, '楼层']
    const table = {
      querySelectorAll: selector => selector === 'thead th' ? headers.map(textContent => ({ textContent })) :
        rows.map(room => {
          const cells = [room, '东区', '一教', '普通教室', '50']
          if (floor != null) cells.push(floor)
          return { cells: cells.map(textContent => ({ textContent })) }
        })
    }
    return {
      querySelector: selector => selector === 'table.gridtable' ? table : range ? { title: range } : null,
      querySelectorAll: () => next ? [{ textContent: '后页' }] : [],
      textContent: ''
    }
  }
  const docs = {
    form: { forms: { namedItem: name => name === 'actionForm' ? form : null }, querySelector: () => null }
  }
  resultPages.forEach((spec, index) => {
    docs['results' + (index + 1)] = { getElementById: id => id === 'freeRoomList' ? grid(spec) : null, querySelector: () => null }
  })
  let formIndex = 0
  let projectPrepares = 0
  const run = vm.runInNewContext('\x28' + source + '\x29', {
    location: new URL(page),
    URL,
    URLSearchParams,
    setTimeout: callback => callback(),
    DOMParser: class { parseFromString(key) { return docs[key] } },
    FormData: function (input) {
      assert.equal(input, form)
      return Object.entries(fields).map(([name, field]) => [name, field.value])
    },
    fetch: async (url, options) => {
      const method = options.method || 'GET'
      const stage = method === 'GET' ? 'form' : 'results'
      assert.equal(options.credentials, 'same-origin')
      assert.equal(options.redirect, 'manual')
      assert.equal(options.headers['X-Requested-With'], 'XMLHttpRequest')
      assert.equal(url.href, method === 'GET' ? formPage.href : resultPage.href)
      const fields = new URLSearchParams(options.body)
      requests.push({ method, fields })
      const status = stage === 'form' ? formStatuses[formIndex++] ?? 200 : resultStatus
      const documentKey = method === 'GET' ? status === 500 && projectMissing ? 'EamsException <span>project not selected</span>' : 'form' :
        'results' + fields.get('pageNo')
      return { type: 'basic', status, ok: status === 200, url: url.href, text: async () => documentKey }
    }
  })
  function prepareProject() {
    projectPrepares += 1
    return Promise.resolve(prepareSucceeds)
  }
  return {
    requests, events, projectPrepares: () => projectPrepares,
    run: query => run(page, query, (phase, status) => events.push([phase, status]), prepareProject)
  }
}

async function verify() {
  const optionsOnly = fixture()
  const options = await optionsOnly.run(null)
  assert.equal(options.choices.campus[0].label, '东区')
  assert.equal(options.rooms, undefined)
  assert.deepEqual(optionsOnly.requests.map(request => request.method), ['GET'])

  const invalid = fixture()
  assert.equal((await invalid.run(time)).error, 'campus_required')
  const stale = await invalid.run({ ...time, campus: '其他校区' })
  assert.equal(stale.error, 'filter_changed')
  assert.equal(stale.choices.campus[0].id, '10')
  assert.deepEqual(invalid.requests.map(request => request.method), ['GET'])

  const query = fixture({ resultPages: [{ rows: ['101'], floor: '2 层' }] })
  const result = await query.run({ ...time, campus: '10', building: '20' })
  assert.equal(result.rooms[0].campus, '东区')
  assert.equal(result.rooms[0].floor, '2 层')
  assert.deepEqual(query.requests.map(request => request.method), ['GET', 'POST'])
  const params = query.requests[1].fields
  assert.deepEqual(params.getAll('classroom.campus.id'), ['10'])
  assert.equal(params.get('classroom.building.id'), '20')
  assert.equal(params.get('cycleTime.dateBegin'), time.date)
  assert.equal(params.get('timeEnd'), time.end)
  assert.equal(params.get('token'), '测试隐藏字段')
  assert.equal(params.get('pageNo'), '1')
  console.log('PASS  筛选只请求 GET，选定有效校区后才提交查询并保留学校表单字段')

  const recovered = fixture({ formStatuses: [500, 200] })
  assert.equal((await recovered.run(null)).choices.campus[0].label, '东区')
  assert.deepEqual(recovered.requests.map(request => request.method), ['GET', 'GET'])
  assert.deepEqual(recovered.events.filter(([phase]) => phase === 'form_status'), [['form_status', 500], ['form_status', 200]])
  assert.equal(recovered.projectPrepares(), 0)
  const unavailable = fixture({ formStatuses: [500, 500] })
  assert.equal((await unavailable.run(null)).status, 500)
  assert.equal(unavailable.requests.length, 2)
  const rejected = fixture({ resultStatus: 500 })
  const failed = await rejected.run({ ...time, campus: '10' })
  assert.equal(failed.stage, 'results')
  assert.equal(failed.status, 500)
  assert.deepEqual(rejected.requests.map(request => request.method), ['GET', 'POST'])
  console.log('PASS  筛选 GET 遇到临时 500 时重试一次，结果 POST 失败直接返回状态')

  const project = fixture({ formStatuses: [500, 200], projectMissing: true })
  assert.equal((await project.run(null)).choices.campus[0].label, '东区')
  assert.equal(project.projectPrepares(), 1)
  assert.deepEqual(project.requests.map(request => request.method), ['GET', 'GET'])
  const noDefault = fixture({ formStatuses: [500], projectMissing: true, prepareSucceeds: false })
  assert.equal((await noDefault.run({ ...time, campus: '10' })).error, 'project_unavailable')
  assert.deepEqual(noDefault.requests.map(request => request.method), ['GET'])
  console.log('PASS  学校提示缺少培养项目时初始化一次，失败时停在查询提交之前')

  const expired = fixture({ formStatuses: [403] })
  const session = await expired.run({ ...time, campus: '10' })
  assert.equal(session.error, 'session')
  assert.equal(session.stage, 'form')
  const external = fixture({ formAction: 'https://example.com/eams/classroom/apply/free!search.action' })
  assert.equal((await external.run({ ...time, campus: '10' })).error, 'form_action')
  assert.deepEqual(external.requests.map(request => request.method), ['GET'])
  console.log('PASS  登录态失效和异常表单地址均会在提交查询前停止')

  const empty = fixture({ resultPages: [{ rows: [], range: '0 - 0 of 0' }] })
  assert.equal((await empty.run({ ...time, campus: '10' })).rooms.length, 0)
  const paged = fixture({ resultPages: [
    { rows: ['101'], range: '1 - 1 of 2', next: true },
    { rows: ['102'], range: '2 - 2 of 2', next: true }
  ] })
  const rooms = (await paged.run({ ...time, campus: '10' })).rooms
  assert.equal(rooms.length, 2)
  assert.deepEqual(paged.requests.slice(1).map(request => request.fields.get('pageNo')), ['1', '2'])
  assert.ok(paged.requests.slice(1).every(request => request.fields.get('classroom.campus.id') === '10'))
  console.log('PASS  零条结果和多页结果均正常返回，翻页沿用原校区')
}

verify().catch(error => {
  console.error(error)
  process.exitCode = 1
})
