// 用虚拟学校表单验证填密边界，无需账号和网络。
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const vm = require('node:vm')

const script = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/eams-auto-login.js'), 'utf8')
const page = 'https://hscas.hstc.edu.cn/cas/login'
const account = ['测试学号', '测试密码']

function fixture({ active = true, captcha = false, action = page, pageUrl = page, mobile = false, alternateAction = false } = {}) {
  let clicks = 0
  const element = (name, show = true) => ({
    name, value: '', placeholder: '', getClientRects: () => show ? [1] : [], dispatchEvent() {}
  })
  const username = element('username')
  const password = element('password')
  const button = {
    ...element(mobile ? 'submit' : 'button'), type: mobile ? 'submit' : 'button', value: '登录',
    hasAttribute: (name) => name === 'formaction' && alternateAction,
    click() { clicks += 1 }
  }
  const inputs = [username, password, element('captcha', captcha), button]
  const tab = { ...element('tab'), textContent: '账号登录', click() { active = true } }
  const form = {
    ...element('form'), method: 'post', action, getClientRects: () => active ? [1] : [],
    querySelector: (s) => inputs.find(i => s.endsWith(`[name="${i.name}"]`)),
    querySelectorAll: (selector) => selector === 'input' ? inputs :
      selector.includes(`input[type="${button.type}"][name="${button.name}"]`) ? [button] : []
  }
  const run = vm.runInNewContext(`(${script})`, {
    location: { href: pageUrl }, document: { forms: [form], querySelectorAll: () => [tab] },
    getComputedStyle: () => ({ visibility: 'visible' }), Event, URL
  })
  return { run, password, username, clicks: () => clicks }
}

const login = fixture({ active: false })
assert.equal(login.run(page, null), 'wait')
assert.equal(login.run(page, null), 'ready')
assert.equal(login.password.value, '')
assert.equal(login.run(page, account), 'submitted')
assert.equal(login.username.value, account[0])
assert.equal(login.password.value, account[1])
assert.equal(login.clicks(), 1)

const service = encodeURIComponent('https://webvpn.hstc.edu.cn/login?cas_login=true')
const portalPage = `https://webvpn.hstc.edu.cn/https/测试/cas/login?service=${service}`
const portalLogin = fixture({ pageUrl: portalPage, action: `${page}?service=${service}` })
assert.equal(portalLogin.run(portalPage, account), 'submitted')
const mobileLogin = fixture({ pageUrl: portalPage, action: `${page}?service=${service}`, mobile: true })
assert.equal(mobileLogin.run(portalPage, null), 'ready')
assert.equal(mobileLogin.run(portalPage, account), 'submitted')
assert.equal(mobileLogin.clicks(), 1)
const changedService = fixture({ pageUrl: portalPage, action: `${page}?service=https://example.com/` })
assert.equal(changedService.run(portalPage, account), 'stop')
assert.equal(changedService.password.value, '')

for (const unsafe of [fixture({ captcha: true, mobile: true }), fixture({ action: 'https://example.com/login' }),
  fixture({ mobile: true, alternateAction: true })]) {
  assert.equal(unsafe.run(page, account), 'stop')
  assert.equal(unsafe.password.value, '')
  assert.equal(unsafe.clicks(), 0)
}

const changedPage = fixture()
assert.equal(changedPage.run(page + '?other=1', account), 'stop')
assert.equal(changedPage.password.value, '')
assert.equal(changedPage.clicks(), 0)
console.log('PASS  手机和电脑账号表单均可识别，遇到验证码、跳转或表单地址变化时停止')
