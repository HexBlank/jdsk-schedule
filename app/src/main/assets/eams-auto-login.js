// 只操作学校已有的账号表单，提交由页面原有的登录按钮完成。
function (page, account) {
  'use strict';

  if (location.href !== page) return 'stop';
  function visible(el) {
    return el && el.getClientRects().length > 0 && getComputedStyle(el).visibility === 'visible';
  }

  function officialAction(candidate) {
    var action = new URL(candidate.action, page);
    var services = action.searchParams.getAll('service');
    return action.origin === 'https://hscas.hstc.edu.cn' && action.pathname === '/cas/login' &&
      !action.username && !action.password && !action.hash &&
      (services.length === 0 || (services.length === 1 && services[0] === new URL(page).searchParams.get('service')));
  }

  var form = Array.from(document.forms).find(function (candidate) {
    return visible(candidate) && candidate.method.toLowerCase() === 'post' &&
      officialAction(candidate) &&
      visible(candidate.querySelector('input[name="username"]')) &&
      visible(candidate.querySelector('input[type="password"][name="password"]'));
  });
  if (!form) {
    if (account) return 'stop';
    var tab = Array.from(document.querySelectorAll('[role="menuitem"]')).find(function (el) {
      return visible(el) && el.textContent.trim() === '账号登录';
    });
    if (tab) tab.click();
    return 'wait';
  }

  function hasChallenge() {
    return Array.from(form.querySelectorAll('input')).some(function (input) {
      return visible(input) && /captcha|验证码|动态码|动态密码/.test(input.name + ' ' + input.placeholder);
    });
  }
  var username = form.querySelector('input[name="username"]');
  var password = form.querySelector('input[type="password"][name="password"]');
  // 电脑版使用普通按钮，手机版使用原生提交按钮。
  var buttons = Array.from(form.querySelectorAll('input[type="button"][name="button"], input[type="submit"][name="submit"]'));
  var button = buttons.find(function (candidate) {
    return visible(candidate) && candidate.value.trim() === '登录';
  });
  if (hasChallenge() || !button || !officialAction(form) || button.hasAttribute('formaction')) return 'stop';
  if (button.disabled || username.disabled || password.disabled) return 'wait';
  if (!account) return 'ready';

  [username, password].forEach(function (field, index) {
    field.value = account[index];
    field.dispatchEvent(new Event('input', {bubbles: true}));
    field.dispatchEvent(new Event('change', {bubbles: true}));
  });
  if (location.href !== page || !officialAction(form) || hasChallenge() || !visible(button) || button.disabled ||
      button.hasAttribute('formaction')) return 'stop';
  button.click();
  return 'submitted';
}
